package app.aaps.pump.ypsopump.bench

import app.aaps.pump.ypsopump.protocol.BasalProgram
import app.aaps.pump.ypsopump.protocol.HistoryRow
import app.aaps.pump.ypsopump.protocol.SystemStatus
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic
import app.aaps.pump.ypsopump.protocol.YpsoClock
import app.aaps.pump.ypsopump.protocol.YpsoCommands
import app.aaps.pump.ypsopump.protocol.YpsoDecoding
import app.aaps.pump.ypsopump.protocol.YpsoEncoding
import app.aaps.pump.ypsopump.protocol.YpsoHistory
import app.aaps.pump.ypsopump.protocol.YpsoSafeVariable
import app.aaps.pump.ypsopump.protocol.YpsoSettings
import app.aaps.pump.ypsopump.protocol.YpsoStatus
import app.aaps.pump.ypsopump.protocol.YpsoWriteStatus
import app.aaps.pump.ypsopump.protocol.ble.MessageWrite
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.time.LocalDate
import java.time.LocalTime
import kotlin.math.abs

/** What a step can do, each action reported as it happens. */
class StepRun(val session: BenchSession, val args: BenchArguments) {

    val report: BenchReport get() = session.report
    val phone: BenchPhone get() = session.phone

    fun say(text: String) = report.line(text)

    /** What the operator should see on the pump's screen once the step has ended. */
    val checklist = mutableListOf<String>()

    private val restores = mutableListOf<Restore>()

    enum class Undo { RESTORED, FAILED, LINK_LOST }

    /**
     * A change to the pump and how to undo it. [read] says whether the pump holds what the restore wants (null when it
     * did not read); [write] puts it there. The first restore write is unconditional when [writeFirst]; any later one
     * follows a read that shows it is needed. [probable] is what the pump most probably holds now.
     */
    class Restore(
        val subject: String,
        val held: String,
        val manual: String,
        val writeFirst: Boolean,
        val read: suspend StepRun.(Restore) -> Boolean?,
        val write: suspend StepRun.() -> Unit
    ) {

        var probable: String = held
        var restoredText: String = "$subject holds $held"
    }

    /**
     * Records [restore], writes and syncs the line that says what the pump held and is about to hold, then makes the
     * change once. The restore runs in [restoreAll], which cancellation and exceptions cannot skip.
     */
    suspend fun change(restore: Restore, intended: String, write: suspend () -> MessageWrite): MessageWrite {
        restores += restore
        report.pending("${restore.subject} holds ${restore.held}, about to hold $intended. If no line \"RESTORED: ${restore.subject}\" follows, ${restore.manual.replaceFirstChar { it.lowercase() }}")
        val written = try {
            write()
        } catch (e: ProbeRefusal) {
            restore.probable = restore.held
            throw e
        } catch (e: Throwable) {
            restore.probable = "$intended or ${restore.held} (the change write ended with ${e::class.simpleName})"
            throw e
        }
        restore.probable = when (written) {
            is MessageWrite.FinalFrameStatus ->
                if (written.status == YpsoWriteStatus.COUNTER_BELOW_FLOOR) "${restore.held} or $intended (the change write answered 139, which once came with an applied write: fact X13)"
                else "${restore.held} (the change write was refused with status ${written.status.code})"
            is MessageWrite.Unsendable       -> restore.held
            MessageWrite.Accepted            -> "$intended (the change write was accepted at the transport)"
            is MessageWrite.UnknownOutcome   -> "$intended or ${restore.held} (the change write's outcome is unknown)"
        }
        return written
    }

    /**
     * Undoes every recorded change; never cancelled. A lost link is reconnected and the pump read before anything is
     * written again. No reconnect starts after [RESTORE_RECONNECT_MILLIS].
     */
    suspend fun restoreAll() = withContext(NonCancellable) {
        while (restores.isNotEmpty()) {
            val restore = restores.removeAt(0)
            say("RESTORING ${restore.subject}: this may take up to 5 minutes (no reconnect starts after ${RESTORE_RECONNECT_MILLIS / 60_000}); do not interrupt")
            val deadline = phone.elapsedMillis() + RESTORE_RECONNECT_MILLIS
            var wrote = false
            var outcome = Undo.LINK_LOST
            for (attempt in 1..RESTORE_ATTEMPTS) {
                if (!session.linkReady) {
                    say("restore of ${restore.subject}: reconnecting, attempt $attempt, at most ${(deadline - phone.elapsedMillis()).coerceAtLeast(0) / 1000} s left")
                    if (!session.reopen(deadline)) break
                }
                outcome = try {
                    if (!(restore.writeFirst && !wrote) && restore.read(this@StepRun, restore) == true) Undo.RESTORED
                    else if (!session.linkReady) Undo.LINK_LOST
                    else {
                        wrote = true
                        restore.write(this@StepRun)
                        when {
                            restore.read(this@StepRun, restore) == true -> Undo.RESTORED
                            session.linkReady                           -> Undo.FAILED
                            else                                        -> Undo.LINK_LOST
                        }
                    }
                } catch (e: LinkDown) {
                    Undo.LINK_LOST
                } catch (e: ProbeRefusal) {
                    say("  restore of ${restore.subject}: ${e.message}")
                    Undo.FAILED
                } catch (e: Exception) {
                    say("  restore of ${restore.subject} stopped by ${e::class.simpleName}")
                    if (session.linkReady) Undo.FAILED else Undo.LINK_LOST
                }
                if (outcome != Undo.LINK_LOST) break
            }
            if (outcome == Undo.RESTORED) report.restored(restore.restoredText)
            else report.restoreFailed("${restore.subject} most probably holds ${restore.probable}; it held ${restore.held} before. ${restore.manual}")
        }
    }

    /** Waits [seconds] while reading status every few seconds, because how long the pump keeps an idle link is unknown. */
    suspend fun waitKeepingLink(seconds: Long, why: String) {
        say("waiting $seconds s, reading status every ${KEEPALIVE_MILLIS / 1000} s: $why")
        val until = phone.elapsedMillis() + seconds * 1000
        while (phone.elapsedMillis() < until) {
            delay(minOf(KEEPALIVE_MILLIS, until - phone.elapsedMillis()))
            if (!session.linkReady) {
                observe("the link went down during the wait: ${session.pump.link.value}")
                return
            }
            if (phone.elapsedMillis() < until) status("keep-alive status")
        }
    }

    fun observe(text: String) = report.line("OBSERVATION: $text")

    suspend fun status(label: String = "system status"): SystemStatus? {
        val body = session.read(YpsoCharacteristic.SYSTEM_STATUS, label) ?: return null
        return when (val status = YpsoStatus.decodeSystemStatus(body)) {
            is YpsoDecoding.Ok      -> status.value.also { say("  $label: $it") }
            is YpsoDecoding.Failure -> null.also { say("  $label does not decode: ${status.reason}") }
        }
    }

    suspend fun glb(characteristic: YpsoCharacteristic, label: String): Long? {
        val body = session.read(characteristic, label) ?: return null
        return when (val value = YpsoSafeVariable.decode(body)) {
            is YpsoDecoding.Ok      -> value.value.also { say("  $label = $it") }
            is YpsoDecoding.Failure -> null.also { say("  $label is not a GLB: ${value.reason}") }
        }
    }

    /** Leaves the setting selector on [id], confirmed by reading it back; writes only when it reads otherwise. */
    suspend fun ensureSetting(id: Int): Boolean {
        val current = glb(YpsoCharacteristic.SETTING_ID, "setting selector")
        if (current == id.toLong()) return true
        val plaintext = when (val select = YpsoCommands.selectSetting(id)) {
            is YpsoEncoding.Ok      -> select.value
            is YpsoEncoding.Refused -> throw ProbeRefusal(select.reason)
        }
        session.write(YpsoCharacteristic.SETTING_ID, plaintext, "select setting $id")
        val counter = session.lastCounter
        val after = glb(YpsoCharacteristic.SETTING_ID, "setting selector")
        if (after == id.toLong() && counter != null) session.confirm(counter)
        if (after != id.toLong()) say("  setting selector reads $after, not $id: the selection is not confirmed")
        return after == id.toLong()
    }

    suspend fun readSetting(id: Int): Long? {
        if (!ensureSetting(id)) return null
        return glb(YpsoCharacteristic.SETTING_VALUE, "setting $id value")
    }

    suspend fun writeSetting(id: Int, value: Long, label: String): MessageWrite? {
        if (!ensureSetting(id)) return null
        return session.write(YpsoCharacteristic.SETTING_VALUE, ProbeEncoders.settingValue(value), label)
    }

    suspend fun activeProgram(): BasalProgram? {
        val value = readSetting(YpsoSettings.ACTIVE_PROGRAM) ?: return null
        return BasalProgram.entries.firstOrNull { it.wire == value }.also { say("  active program: ${it ?: "not understood ($value)"}") }
    }

    suspend fun date(label: String): LocalDate? {
        val body = session.read(YpsoCharacteristic.SYSTEM_DATE, label) ?: return null
        return when (val date = YpsoClock.decodeDate(body)) {
            is YpsoDecoding.Ok      -> date.value.also { say("  $label: $it") }
            is YpsoDecoding.Failure -> null.also { say("  $label does not decode: ${date.reason}") }
        }
    }

    suspend fun time(label: String): LocalTime? {
        val body = session.read(YpsoCharacteristic.SYSTEM_TIME, label) ?: return null
        return when (val time = YpsoClock.decodeTime(body)) {
            is YpsoDecoding.Ok      -> time.value.also { say("  $label: $it") }
            is YpsoDecoding.Failure -> null.also { say("  $label does not decode: ${time.reason}") }
        }
    }

    class Witness(val before: Long, val target: Long, val after: Long?, val write: MessageWrite) {

        val applied: Boolean get() = after == target

        fun classify(): String = when (after) {
            null       -> "unknown: the selector did not read back"
            target     -> "applied: the selector moved $before -> $target"
            before     -> "not applied: the selector stayed at $before"
            before + 1 -> "not applied: the selector moved one step ($before -> ${before + 1}), as a value read's auto-advance would (fact H6)"
            else       -> "unexplained: the selector moved $before -> $after, requested $target"
        }
    }

    /**
     * One event selector write whose effect is told from auto-advance: the index is read twice
     * before (an index read must not move it), the target is at least [MIN_DISTANCE] from the index and from the index
     * plus one and from every target in [avoid], no value is read in between, and the index is read once after.
     */
    suspend fun witnessedEventWrite(label: String, counter: Long? = null, avoid: Set<Long> = emptySet(), tamper: Boolean = false): Witness? {
        val count = glb(YpsoCharacteristic.EVENT_COUNT, "event count") ?: return null
        val first = glb(YpsoCharacteristic.EVENT_INDEX, "event index") ?: return null
        val second = glb(YpsoCharacteristic.EVENT_INDEX, "event index again") ?: return null
        if (first != second) {
            observe("the event index moved between two index reads ($first -> $second); a selector write cannot be told from it, so none was sent")
            return null
        }
        val target = farTarget(second, count, avoid) ?: throw ProbeRefusal("no event index at least $MIN_DISTANCE from $second among $count rows")
        val plaintext = when (val select = YpsoCommands.selectEvent(target.toInt())) {
            is YpsoEncoding.Ok      -> select.value
            is YpsoEncoding.Refused -> throw ProbeRefusal(select.reason)
        }
        val write = session.write(YpsoCharacteristic.EVENT_INDEX, plaintext, "$label: select event $target", counter, tamper)
        val used = session.lastCounter
        val after = glb(YpsoCharacteristic.EVENT_INDEX, "event index after")
        if (after == target && used != null) session.confirm(used)
        return Witness(second, target, after, write).also { observe("$label: ${SessionText.write(write)}; ${it.classify()}") }
    }

    /** Selects the newest event and reads [rows] rows; each value read moves the selector one row older. */
    suspend fun newestEvents(rows: Int) {
        val plaintext = (YpsoCommands.selectEvent(0) as YpsoEncoding.Ok).value
        session.write(YpsoCharacteristic.EVENT_INDEX, plaintext, "select newest event")
        if (glb(YpsoCharacteristic.EVENT_INDEX, "event index") != 0L) {
            say("  the event selector is not on 0; no rows read")
            return
        }
        repeat(rows) { row ->
            val body = session.read(YpsoCharacteristic.EVENT_VALUE, "event row $row") ?: return
            say(
                when (val decoded = YpsoHistory.decodeRow(body)) {
                    is YpsoDecoding.Ok      -> "  event row $row: ${describe(decoded.value)}"
                    is YpsoDecoding.Failure -> "  event row $row does not decode: ${decoded.reason}"
                }
            )
        }
    }

    /** Milliseconds from now until the pump is first seen advertising, or null within [seconds]. */
    suspend fun advertisingWithin(seconds: Long): Long? = coroutineScope {
        val started = phone.elapsedMillis()
        val seen = async(start = CoroutineStart.UNDISPATCHED) { session.pump.scanner.scannedDevices.first { session.isPump(it) } }
        session.pump.scanner.startScan()
        try {
            withTimeoutOrNull(seconds * 1000) { seen.await() }?.let { phone.elapsedMillis() - started }
        } finally {
            seen.cancel()
            session.pump.scanner.stopScan()
        }
    }

    suspend fun waitSeconds(seconds: Long, why: String) {
        say("waiting $seconds s: $why")
        delay(seconds * 1000)
    }

    companion object {

        const val MIN_DISTANCE = 10L
        const val RESTORE_ATTEMPTS = 3
        const val RESTORE_RECONNECT_MILLIS = 180_000L
        const val KEEPALIVE_MILLIS = 5_000L

        fun farTarget(index: Long, count: Long, avoid: Set<Long>): Long? =
            (1..count / 100).asSequence().map { (index + it * 100 + 37) % count }
                .firstOrNull { t -> abs(t - index) >= MIN_DISTANCE && abs(t - index - 1) >= MIN_DISTANCE && avoid.none { abs(it - t) < MIN_DISTANCE } }

        fun describe(row: HistoryRow): String = with(row) {
            "type $type, values $value1 $value2 $value3, sequence $sequence, pump clock $pumpWallClock, ring index $ringIndex"
        }
    }
}

object SessionText {

    fun write(write: MessageWrite): String = BenchSession.describe(write)
}
