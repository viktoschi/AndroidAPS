package app.aaps.pump.ypsopump.history

import app.aaps.pump.ypsopump.link.EncryptedRead
import app.aaps.pump.ypsopump.link.EncryptedWrite
import app.aaps.pump.ypsopump.link.YpsoLink
import app.aaps.pump.ypsopump.protocol.BolusState
import app.aaps.pump.ypsopump.protocol.HistoryRow
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic
import app.aaps.pump.ypsopump.protocol.YpsoClock
import app.aaps.pump.ypsopump.protocol.YpsoCommands
import app.aaps.pump.ypsopump.protocol.YpsoDecoding
import app.aaps.pump.ypsopump.protocol.YpsoEncoding
import app.aaps.pump.ypsopump.protocol.YpsoHistory
import app.aaps.pump.ypsopump.protocol.YpsoLimits
import app.aaps.pump.ypsopump.protocol.YpsoStatus
import app.aaps.pump.ypsopump.session.YpsoSession
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime

/** Where a scan stops reading toward older rows. Sequences are event sequences, never ring indexes. */
sealed interface ScanFrom {

    /** First connection: the newest row, or an older bolus the pump delivers, becomes the anchor (see [ScanEnd.Anchored]). */
    data object Newest : ScanFrom

    /** Rows newer than [sequence], the newest row the caller has accounted. */
    data class Cursor(val sequence: Long) : ScanFrom

    /** Continues a scan that ended in [ScanEnd.Backlog]. */
    data class Resume(val point: ResumePoint) : ScanFrom
}

/**
 * Where a scan with a backlog stopped: [headSequence] was the newest row then, and [rowSequence] the oldest row read,
 * at [ringIndex] then.
 */
data class ResumePoint(val cursor: Long, val headSequence: Long, val rowSequence: Long, val ringIndex: Int)

/** The pump clock read once, at phone time [phoneMillis] and monotonic time [elapsedMillis], give or take [uncertaintyMillis]. */
data class PumpClockReading(val pumpWallClock: LocalDateTime, val phoneMillis: Long, val uncertaintyMillis: Long, val elapsedMillis: Long) {

    /** The pump's wall clock at monotonic time [elapsedMillis]: the pump's clock does not move when the phone's does. */
    fun carriedTo(elapsedMillis: Long): LocalDateTime = pumpWallClock.plus(Duration.ofMillis(elapsedMillis - this.elapsedMillis))
}

/** The pump's time of day, read over the monotonic [span], with the phone's clock as it stood at the end of it. */
class TimeRead(val wall: LocalTime, val span: LongRange, private val phoneAfter: Long) {

    fun reading(date: LocalDate): PumpClockReading {
        val length = span.last - span.first
        val half = (length + 1) / 2
        return PumpClockReading(date.atTime(wall), phoneAfter - half, half, span.first + length / 2)
    }
}

sealed interface ScanEnd {

    /**
     * [delivering] is the sequence of the oldest bolus the pump delivered when the scan began. [row] is the anchor: that
     * bolus's row when it is older than the newest row and the scan read down to it, with every row above it in
     * [HistoryScan.Read.rows]; else the newest row.
     */
    data class Anchored(val row: HistoryRow, val delivering: Long?) : ScanEnd

    /** The cursor's row, as read in this scan. */
    data class ReachedCursor(val row: HistoryRow) : ScanEnd

    /** The cursor's row is not in the ring: [olderRow] is the first row read below the cursor, null at the ring's end. */
    data class CursorMissing(val olderRow: HistoryRow?) : ScanEnd

    /** The row or time budget ran out above the cursor. */
    data class Backlog(val resume: ResumePoint) : ScanEnd

    /** The row at [ringIndex] did not decode; no row below it was read. */
    data class Unreadable(val ringIndex: Int, val reason: String) : ScanEnd
}

sealed interface HistoryScan {

    /**
     * [clock] was read before any row was written that [rows] or [head] holds: read before [head] when no row read shows
     * one written later, else again after the rows, with [head] reading the same before and after. [rows] are newest first and every one is
     * newer than the cursor. They are contiguous in the ring, except after a [ScanFrom.Resume]: there the rows newer
     * than the earlier head come first, then those below the resume point.
     */
    class Read(
        val rebootCounter: Long,
        val clock: PumpClockReading,
        val count: Int,
        val head: HistoryRow,
        val rows: List<HistoryRow>,
        val end: ScanEnd
    ) : HistoryScan

    /** The ring changed during the scan, or the selector could not be held: nothing read is complete. */
    data class Unsettled(val reason: String) : HistoryScan

    /** The resume point cannot be found from the newest row any more: the next scan starts from its cursor again. */
    data class ResumeLost(val reason: String) : HistoryScan

    /** No clock read, so no row is returned. The link is left as the clock read left it. */
    data class ClockNotRead(val reason: String) : HistoryScan

    /** The reboot counter rose after the scan's first read. */
    data object PumpRestarted : HistoryScan

    data object KeyRejected : HistoryScan

    data object NotConnected : HistoryScan

    data class SelectorNotWritten(val write: EncryptedWrite) : HistoryScan

    data class NotRead(val reason: String) : HistoryScan

    data object TimedOut : HistoryScan
}

/**
 * @property maxRows rows read toward the cursor in one scan, the head included.
 * @property walkMillis after this the scan reads no further row and finishes.
 * @property deadlineMillis the whole scan; reaching it cancels the step in flight, which closes the link.
 */
data class ScanLimits(val maxRows: Int = 100, val walkMillis: Long = 30_000L, val deadlineMillis: Long = 90_000L)

/**
 * Reads the newest part of the event history and the pump clock over [link], with selector writes and reads only.
 * Each row's own ring index shows where the selector stood when it was read, so the selector is written to the newest
 * row once and then left to advance by itself, and written again only where a row shows it elsewhere.
 */
class YpsoHistoryScanner(
    private val link: YpsoLink,
    private val session: YpsoSession,
    private val now: () -> Long,
    private val elapsed: () -> Long,
    private val limits: ScanLimits = ScanLimits()
) {

    suspend fun scan(from: ScanFrom): HistoryScan =
        withTimeoutOrNull(limits.deadlineMillis) {
            try {
                Pass(from).run()
            } catch (stop: Stop) {
                stop.result
            }
        } ?: HistoryScan.TimedOut

    private class Stop(val result: HistoryScan) : Exception(null, null, false, false)

    private inner class Pass(private val from: ScanFrom) {

        private val started = now()
        private var rebootCounter: Long? = null
        private var reselects = 0
        private val rows = ArrayList<HistoryRow>()

        suspend fun run(): HistoryScan {
            val count = readCount()
            val delivering = if (from == ScanFrom.Newest) oldestBolusDelivering() else null
            var clock = readClock()
            select(0)
            val head = next(0) ?: return HistoryScan.NotRead("the newest row does not decode")
            val end = when (from) {
                ScanFrom.Newest    -> anchor(count, head, delivering)
                is ScanFrom.Cursor -> walk(count, head, from.sequence)
                is ScanFrom.Resume -> resume(count, head, from.point)
            }
            if (!placesRows(clock, end)) {
                clock = readClock()
                select(0)
                val after = next(0) ?: return HistoryScan.Unsettled("the newest row no longer decodes")
                if (after != head) return HistoryScan.Unsettled("the newest row changed during the scan")
            }
            return HistoryScan.Read(rebootCounter!!, clock, count, head, rows.toList(), end)
        }

        /**
         * Whether [clock], read before the newest row, places the rows read. A row written after it, a clock set's change
         * row included, is stamped at or after it by the clock it was written under. The rows of an anchor or of a broken
         * walk are not all new rows read from the newest down, so those always read the clock again.
         */
        private fun placesRows(clock: PumpClockReading, end: ScanEnd): Boolean =
            (end is ScanEnd.ReachedCursor || end is ScanEnd.Backlog) && rows.none { !it.pumpWallClock.isBefore(clock.pumpWallClock) }

        /** The older of the bolus blocks delivering, by the sequence of its row. */
        private suspend fun oldestBolusDelivering(): Long? =
            when (val status = YpsoStatus.decodeBolusStatus(body(YpsoCharacteristic.BOLUS_STATUS))) {
                is YpsoDecoding.Ok      -> with(status.value) {
                    listOfNotNull(fast.sequence.takeIf { fast.state != BolusState.IDLE }, slow.sequence.takeIf { slow.state != BolusState.IDLE }).minOrNull()
                }

                is YpsoDecoding.Failure -> stop(HistoryScan.NotRead("bolus status: ${status.reason}"))
            }

        private suspend fun anchor(count: Int, head: HistoryRow, delivering: Long?): ScanEnd {
            if (delivering == null || delivering >= head.sequence) return ScanEnd.Anchored(head, delivering)
            rows += head
            val end = walkBelow(count, head, 1, delivering, head.sequence)
            if (end is ScanEnd.ReachedCursor) return ScanEnd.Anchored(end.row, delivering)
            rows.clear()
            return ScanEnd.Anchored(head, delivering)
        }

        private suspend fun walk(count: Int, head: HistoryRow, cursor: Long): ScanEnd = when {
            head.sequence == cursor -> ScanEnd.ReachedCursor(head)
            head.sequence < cursor  -> ScanEnd.CursorMissing(head)
            else                    -> {
                rows += head
                walkBelow(count, head, 1, cursor, head.sequence)
            }
        }

        private suspend fun resume(count: Int, head: HistoryRow, point: ResumePoint): ScanEnd {
            var newer = head
            var index = 0
            while (newer.sequence > point.headSequence) {
                rows += newer
                index++
                if (index >= count || rows.size >= limits.maxRows) stop(HistoryScan.ResumeLost("the earlier head was not found within the budget"))
                newer = next(index) ?: return ScanEnd.Unreadable(index, "row does not decode")
                if (newer.sequence >= rows.last().sequence) stop(HistoryScan.Unsettled("a row was added during the scan"))
            }
            if (newer.sequence != point.headSequence) stop(HistoryScan.ResumeLost("the earlier head is no longer in the ring"))
            val resumeAt = point.ringIndex + index
            if (resumeAt >= count) return ScanEnd.CursorMissing(null)
            select(resumeAt)
            val row = next(resumeAt) ?: return ScanEnd.Unreadable(resumeAt, "row does not decode")
            if (row.sequence != point.rowSequence) stop(HistoryScan.Unsettled("the resume row is not where it was"))
            return walkBelow(count, head, resumeAt + 1, point.cursor, row.sequence)
        }

        private suspend fun walkBelow(count: Int, head: HistoryRow, from: Int, cursor: Long, newerSequence: Long): ScanEnd {
            var index = from
            var previous = newerSequence
            while (true) {
                if (index >= count) return ScanEnd.CursorMissing(null)
                if (rows.size >= limits.maxRows || now() - started >= limits.walkMillis)
                    return ScanEnd.Backlog(ResumePoint(cursor, head.sequence, previous, index - 1))
                val row = next(index) ?: return ScanEnd.Unreadable(index, "row does not decode")
                when {
                    row.sequence >= previous -> stop(HistoryScan.Unsettled("a row was added during the scan"))
                    row.sequence == cursor   -> return ScanEnd.ReachedCursor(row)
                    row.sequence < cursor    -> return ScanEnd.CursorMissing(row)
                }
                rows += row
                previous = row.sequence
                index++
            }
        }

        /** The row at [index]: the one the selector stands on, or, when that row shows it elsewhere, the one read after selecting [index]. */
        private suspend fun next(index: Int): HistoryRow? {
            while (true) {
                val row = (YpsoHistory.decodeRow(body(YpsoCharacteristic.EVENT_VALUE)) as? YpsoDecoding.Ok)?.value ?: return null
                if (row.ringIndex == index) return row
                if (++reselects > MAX_RESELECTS) stop(HistoryScan.Unsettled("the selector kept moving"))
                select(index)
            }
        }

        private suspend fun readCount(): Int = when (val count = YpsoHistory.decodeCount(body(YpsoCharacteristic.EVENT_COUNT))) {
            is YpsoDecoding.Ok      -> count.value.takeIf { it <= YpsoLimits.EVENT_RING_SIZE }?.toInt()
                ?: stop(HistoryScan.NotRead("event count ${count.value}"))

            is YpsoDecoding.Failure -> stop(HistoryScan.NotRead("event count: ${count.reason}"))
        }

        private suspend fun select(index: Int) {
            val body = (YpsoCommands.selectEvent(index) as YpsoEncoding.Ok).value
            when (val written = link.write(YpsoCharacteristic.EVENT_INDEX, body)) {
                EncryptedWrite.Accepted     -> sameBoot()
                EncryptedWrite.KeyRejected  -> stop(HistoryScan.KeyRejected)
                EncryptedWrite.NotConnected -> stop(HistoryScan.NotConnected)
                else                        -> stop(HistoryScan.SelectorNotWritten(written))
            }
        }

        /** Midnight can fall between the date and the time read only when the time read is no further into the day than the two reads took. */
        private suspend fun readClock(): PumpClockReading {
            val started = elapsed()
            val dateBefore = clockPart(YpsoCharacteristic.SYSTEM_DATE, YpsoClock::decodeDate)
            var time = timeRead()
            var date = dateBefore
            if (time.wall.toSecondOfDay() * 1_000L <= time.span.last - started) {
                date = clockPart(YpsoCharacteristic.SYSTEM_DATE, YpsoClock::decodeDate)
                if (date != dateBefore) {
                    time = timeRead()
                    if (clockPart(YpsoCharacteristic.SYSTEM_DATE, YpsoClock::decodeDate) != date) stop(HistoryScan.ClockNotRead("the date changed twice during the clock read"))
                }
            }
            return time.reading(date)
        }

        private suspend fun timeRead(): TimeRead {
            val before = elapsed()
            val time = clockPart(YpsoCharacteristic.SYSTEM_TIME, YpsoClock::decodeTime)
            return TimeRead(time, before..elapsed(), now())
        }

        private suspend fun <T> clockPart(characteristic: YpsoCharacteristic, decode: (ByteArray) -> YpsoDecoding<T>): T =
            when (val read = encrypted(characteristic)) {
                is Got.Body    -> when (val decoded = decode(read.body)) {
                    is YpsoDecoding.Ok      -> decoded.value
                    is YpsoDecoding.Failure -> stop(HistoryScan.ClockNotRead("$characteristic: ${decoded.reason}"))
                }

                is Got.NotRead -> stop(HistoryScan.ClockNotRead("$characteristic: ${read.reason}"))
            }

        private suspend fun body(characteristic: YpsoCharacteristic): ByteArray = when (val read = encrypted(characteristic)) {
            is Got.Body    -> read.body
            is Got.NotRead -> stop(HistoryScan.NotRead("$characteristic: ${read.reason}"))
        }

        /** Ends the scan on a lost link, a rejected key, or a reboot after the scan's first read; any other failure is the caller's. */
        private suspend fun encrypted(characteristic: YpsoCharacteristic): Got = when (val read = link.read(characteristic)) {
            is EncryptedRead.Body      -> {
                sameBoot()
                Got.Body(read.body)
            }

            EncryptedRead.KeyRejected  -> stop(HistoryScan.KeyRejected)
            EncryptedRead.NotConnected -> stop(HistoryScan.NotConnected)
            is EncryptedRead.NotRead   -> if (link.isReady) Got.NotRead(read.reason) else stop(HistoryScan.NotConnected)
        }

        /** A selector write on a reopened link reads status first, which can take a reboot the scan's reads never show. */
        private fun sameBoot() {
            val current = session.rebootCounter
            if (rebootCounter == null) rebootCounter = current
            else if (current != rebootCounter) stop(HistoryScan.PumpRestarted)
        }
    }

    private sealed interface Got {

        class Body(val body: ByteArray) : Got
        class NotRead(val reason: String) : Got
    }

    private fun stop(result: HistoryScan): Nothing = throw Stop(result)

    private companion object {

        const val MAX_RESELECTS = 2
    }
}
