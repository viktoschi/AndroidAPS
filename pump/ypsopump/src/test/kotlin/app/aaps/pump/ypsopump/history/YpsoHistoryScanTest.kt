package app.aaps.pump.ypsopump.history

import app.aaps.pump.ypsopump.Rig
import app.aaps.pump.ypsopump.emulator.YpsoEmulatorBleTransport
import app.aaps.pump.ypsopump.link.EncryptedRead
import app.aaps.pump.ypsopump.link.EncryptedWrite
import app.aaps.pump.ypsopump.link.LinkOpen
import app.aaps.pump.ypsopump.link.StatusRead
import app.aaps.pump.ypsopump.protocol.HistoryRow
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.BOLUS_START_STOP
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.BOLUS_STATUS
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.EVENT_COUNT
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.EVENT_INDEX
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.EVENT_VALUE
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.SYSTEM_DATE
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.SYSTEM_TIME
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.TEMP_BASAL_START_STOP
import app.aaps.pump.ypsopump.protocol.YpsoChecksum
import app.aaps.pump.ypsopump.protocol.YpsoClock
import app.aaps.pump.ypsopump.protocol.YpsoCommands
import app.aaps.pump.ypsopump.protocol.YpsoDecoding
import app.aaps.pump.ypsopump.protocol.YpsoEncoding
import app.aaps.pump.ypsopump.protocol.YpsoHistory
import app.aaps.pump.ypsopump.protocol.YpsoWriteStatus
import app.aaps.pump.ypsopump.protocol.ble.GattWrite
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

class YpsoHistoryScanTest {

    private class Bench(val rig: Rig, val radio: ScanRadio, val limits: ScanLimits) {

        val scanner: YpsoHistoryScanner get() = YpsoHistoryScanner(rig.link, rig.session, ::phoneNow, { rig.test.testScheduler.currentTime }, limits)

        var phoneSetBy = 0L

        fun phoneNow(): Long = Rig.PHONE_START + rig.test.testScheduler.currentTime + phoneSetBy

        suspend fun scan(from: ScanFrom): HistoryScan = scanner.scan(from)

        /** The ring as a reader that selects every row by itself sees it, newest first. */
        suspend fun ring(rows: Int): List<HistoryRow> = (0 until rows).map { index ->
            assertThat(rig.link.write(EVENT_INDEX, select(index))).isEqualTo(EncryptedWrite.Accepted)
            val body = (rig.link.read(EVENT_VALUE) as EncryptedRead.Body).body
            (YpsoHistory.decodeRow(body) as YpsoDecoding.Ok).value.also { assertThat(it.ringIndex).isEqualTo(index) }
        }.also { radio.reads.clear(); radio.writes.clear() }

        suspend fun reopen() {
            assertThat(rig.open()).isInstanceOf(LinkOpen.Ready::class.java)
        }

        suspend fun pumpClock(): LocalDateTime {
            val date = (YpsoClock.decodeDate((rig.link.read(SYSTEM_DATE) as EncryptedRead.Body).body) as YpsoDecoding.Ok).value
            val time = (YpsoClock.decodeTime((rig.link.read(SYSTEM_TIME) as EncryptedRead.Body).body) as YpsoDecoding.Ok).value
            return date.atTime(time).also { radio.reads.clear(); radio.writes.clear() }
        }

        suspend fun command(characteristic: YpsoCharacteristic, body: YpsoEncoding<ByteArray>) =
            assertThat(rig.link.write(characteristic, (body as YpsoEncoding.Ok).value)).isEqualTo(EncryptedWrite.Accepted)

        fun stopAndRun() {
            assertThat(rig.pump.suspendOnPump(true)).isTrue()
            assertThat(rig.pump.suspendOnPump(false)).isTrue()
        }

        suspend fun tempBasal() {
            command(TEMP_BASAL_START_STOP, YpsoCommands.startTempBasal(50, 30))
            command(TEMP_BASAL_START_STOP, YpsoEncoding.Ok(YpsoCommands.stopTempBasal()))
        }
    }

    private suspend fun TestScope.bench(limits: ScanLimits = ScanLimits()): Bench {
        var radio: ScanRadio? = null
        val rig = Rig(this, wrap = { emulator -> ScanRadio(emulator).also { radio = it } })
        rig.pair()
        return Bench(rig, radio!!, limits)
    }

    private fun HistoryScan.read(): HistoryScan.Read {
        assertThat(this).isInstanceOf(HistoryScan.Read::class.java)
        return this as HistoryScan.Read
    }

    private fun List<HistoryRow>.ids(): List<Long> = map { it.sequence }

    private fun HistoryRow.content(): HistoryRow = copy(ringIndex = 0)

    @Test
    fun `with no cursor the scan anchors at the newest row and reads no older one`() = runTest {
        val bench = bench()
        val newest = bench.ring(1).single()

        val read = bench.scan(ScanFrom.Newest).read()

        assertThat(read.end).isEqualTo(ScanEnd.Anchored(newest, null))
        assertThat(read.rows).isEmpty()
        assertThat(read.head).isEqualTo(newest)
        assertThat(bench.radio.readsOf(EVENT_VALUE)).isEqualTo(2)
        assertThat(bench.radio.readsOf(BOLUS_STATUS)).isEqualTo(1)
    }

    @Test
    fun `with no cursor and a square bolus running below the newest row the scan anchors at the bolus with every row above it`() = runTest {
        val bench = bench()
        bench.command(BOLUS_START_STOP, YpsoCommands.extendedBolus(300, 60))
        bench.tempBasal()
        bench.tempBasal()
        val ring = bench.ring(3)
        assertThat(ring[2].type).isEqualTo(SQUARE_RUNNING)

        val read = bench.scan(ScanFrom.Newest).read()

        assertThat(read.end).isEqualTo(ScanEnd.Anchored(ring[2], ring[2].sequence))
        assertThat(read.rows).isEqualTo(ring.take(2))
        assertThat(read.head).isEqualTo(ring[0])
    }

    @Test
    fun `with no cursor and a square bolus whose block reads state 2 below the newest row the scan anchors at the bolus`() = runTest {
        val bench = bench()
        bench.command(BOLUS_START_STOP, YpsoCommands.extendedBolus(300, 60))
        bench.tempBasal()
        val ring = bench.ring(2)
        bench.radio.rewrite = { characteristic, _, body ->
            if (characteristic == BOLUS_STATUS) YpsoChecksum.append(body.copyOf(42).also { it[13] = 2 }) else null
        }

        val read = bench.scan(ScanFrom.Newest).read()

        assertThat(read.end).isEqualTo(ScanEnd.Anchored(ring[1], ring[1].sequence))
        assertThat(read.rows).isEqualTo(ring.take(1))
    }

    @Test
    fun `with no cursor and a running bolus too deep for the scan's limits the anchor is the newest row and the bolus is named`() = runTest {
        val bench = bench(ScanLimits(maxRows = 2))
        bench.command(BOLUS_START_STOP, YpsoCommands.extendedBolus(300, 60))
        repeat(3) { bench.tempBasal() }
        val ring = bench.ring(4)

        val read = bench.scan(ScanFrom.Newest).read()

        assertThat(read.end).isEqualTo(ScanEnd.Anchored(ring[0], ring[3].sequence))
        assertThat(read.rows).isEmpty()
    }

    @Test
    fun `a scan that finds no row above the cursor costs five pump operations, one of them a write`() = runTest {
        val bench = bench()
        val newest = bench.ring(1).single()
        val commits = bench.rig.store.commits

        val read = bench.scan(ScanFrom.Cursor(newest.sequence)).read()

        assertThat(read.end).isEqualTo(ScanEnd.ReachedCursor(newest))
        assertThat(bench.rig.store.commits - commits).isEqualTo(5)
        assertThat(bench.radio.writesOf(EVENT_INDEX)).isEqualTo(1)
        assertThat(bench.radio.readsOf(SYSTEM_DATE)).isEqualTo(1)
    }

    @Test
    fun `a row written after the clock read is returned with the clock read again after it`() = runTest {
        val bench = bench()
        val ring = bench.ring(21)
        bench.radio.afterRead = { characteristic, ordinal ->
            if (characteristic == SYSTEM_TIME && ordinal == 1) assertThat(bench.rig.pump.suspendOnPump(true)).isTrue()
        }

        val read = bench.scan(ScanFrom.Cursor(ring[20].sequence)).read()

        assertThat(read.rows.drop(1)).isEqualTo(ring.take(20).map { it.copy(ringIndex = it.ringIndex + 1) })
        assertThat(read.head.type).isEqualTo(STOP_OR_RUN)
        assertThat(bench.radio.readsOf(SYSTEM_TIME)).isEqualTo(2)
        assertThat(read.clock.pumpWallClock).isAtLeast(read.head.pumpWallClock)
    }

    @Test
    fun `a clock set on the pump after the clock read makes the scan read the clock again`() = runTest {
        val bench = bench()
        val ring = bench.ring(21)
        val earlier = bench.pumpClock().minusHours(1)
        bench.radio.afterRead = { characteristic, ordinal ->
            if (characteristic == SYSTEM_TIME && ordinal == 1) {
                assertThat(bench.rig.pump.setClockOnPump(earlier)).isTrue()
                assertThat(bench.rig.pump.suspendOnPump(true)).isTrue()
            }
        }

        val read = bench.scan(ScanFrom.Cursor(ring[20].sequence)).read()

        assertThat(read.rows.map { it.type }.take(2)).isEqualTo(listOf(STOP_OR_RUN, TIME_SET))
        assertThat(Duration.between(read.head.pumpWallClock, read.clock.pumpWallClock).toMillis()).isIn(0L..10_000L)
    }

    @Test
    fun `a resumed scan stops above a row over the earlier head that does not decode`() = runTest {
        val bench = bench(ScanLimits(maxRows = 10))
        val ring = bench.ring(26)
        val backlog = bench.scan(ScanFrom.Cursor(ring[25].sequence)).read().end as ScanEnd.Backlog
        bench.stopAndRun()
        val added = bench.ring(3)
        bench.radio.rewrite = { characteristic, ordinal, body ->
            if (characteristic == EVENT_VALUE && ordinal == 2) body.copyOf().also { it[4] = (it[4] + 1).toByte() } else null
        }

        val read = bench.scan(ScanFrom.Resume(backlog.resume)).read()

        assertThat(read.rows).isEqualTo(added.take(1))
        assertThat(read.end).isEqualTo(ScanEnd.Unreadable(1, "row does not decode"))
    }

    @Test
    fun `a resumed scan whose resume row does not decode stops there`() = runTest {
        val bench = bench(ScanLimits(maxRows = 10))
        val ring = bench.ring(26)
        val backlog = bench.scan(ScanFrom.Cursor(ring[25].sequence)).read().end as ScanEnd.Backlog
        bench.stopAndRun()
        val added = bench.ring(3)
        bench.radio.rewrite = { characteristic, ordinal, body ->
            if (characteristic == EVENT_VALUE && ordinal == 4) body.copyOf().also { it[4] = (it[4] + 1).toByte() } else null
        }

        val read = bench.scan(ScanFrom.Resume(backlog.resume)).read()

        assertThat(read.rows).isEqualTo(added.take(2))
        assertThat(read.end).isEqualTo(ScanEnd.Unreadable(backlog.resume.ringIndex + 2, "row does not decode"))
    }

    @Test
    fun `a scan returns every row newer than the cursor, newest first, and the cursor's row read afresh`() = runTest {
        val bench = bench()
        val ring = bench.ring(31)

        val read = bench.scan(ScanFrom.Cursor(ring[30].sequence)).read()

        assertThat(read.rows).isEqualTo(ring.take(30))
        assertThat(read.end).isEqualTo(ScanEnd.ReachedCursor(ring[30]))
        assertThat(read.head).isEqualTo(ring[0])
        assertThat(read.rebootCounter).isEqualTo(bench.rig.session.rebootCounter)
    }

    @Test
    fun `a cursor at the newest row returns no rows`() = runTest {
        val bench = bench()
        val newest = bench.ring(1).single()

        val read = bench.scan(ScanFrom.Cursor(newest.sequence)).read()

        assertThat(read.rows).isEmpty()
        assertThat(read.end).isEqualTo(ScanEnd.ReachedCursor(newest))
    }

    @Test
    fun `the selector is written once to the newest row and then advances by itself`() = runTest {
        val bench = bench()
        val ring = bench.ring(41)

        val read = bench.scan(ScanFrom.Cursor(ring[40].sequence)).read()

        assertThat(read.rows).hasSize(40)
        assertThat(bench.radio.writesOf(EVENT_INDEX)).isEqualTo(1)
        assertThat(bench.radio.readsOf(EVENT_VALUE)).isEqualTo(41)
    }

    @Test
    fun `a selector another key holder left elsewhere before the scan does not shift the rows`() = runTest {
        val bench = bench()
        val ring = bench.ring(21)
        val session = bench.rig.store.session!!
        bench.rig.otherHolderWrites(EVENT_INDEX, select(57), session.writeCounter + 500, session.rebootCounter)
        bench.reopen()

        val read = bench.scan(ScanFrom.Cursor(ring[20].sequence)).read()

        assertThat(read.rows).isEqualTo(ring.take(20))
        assertThat(read.end).isEqualTo(ScanEnd.ReachedCursor(ring[20]))
    }

    @Test
    fun `a selector moved by another operation during the scan is written again where the row showed it`() = runTest {
        val bench = bench()
        val ring = bench.ring(21)
        bench.radio.afterRead = { characteristic, ordinal ->
            if (characteristic == EVENT_VALUE && ordinal == 6) launch(start = CoroutineStart.UNDISPATCHED) { bench.rig.link.write(EVENT_INDEX, select(0)) }
        }

        val read = bench.scan(ScanFrom.Cursor(ring[20].sequence)).read()

        assertThat(read.rows).isEqualTo(ring.take(20))
        assertThat(read.end).isEqualTo(ScanEnd.ReachedCursor(ring[20]))
        assertThat(bench.radio.writesOf(EVENT_INDEX)).isEqualTo(1 + 1 + 1)
    }

    @Test
    fun `a selector that keeps moving leaves the scan unsettled`() = runTest {
        val bench = bench()
        val ring = bench.ring(21)
        bench.radio.afterRead = { characteristic, ordinal ->
            if (characteristic == EVENT_VALUE && ordinal >= 4) launch(start = CoroutineStart.UNDISPATCHED) { bench.rig.link.write(EVENT_INDEX, select(0)) }
        }

        assertThat(bench.scan(ScanFrom.Cursor(ring[20].sequence))).isInstanceOf(HistoryScan.Unsettled::class.java)
    }

    @Test
    fun `a row added on the pump while rows are read leaves the scan unsettled`() = runTest {
        val bench = bench()
        val ring = bench.ring(21)
        bench.radio.afterRead = { characteristic, ordinal ->
            if (characteristic == EVENT_VALUE && ordinal == 5) assertThat(bench.rig.pump.suspendOnPump(true)).isTrue()
        }

        val scan = bench.scan(ScanFrom.Cursor(ring[20].sequence))

        assertThat(scan).isInstanceOf(HistoryScan.Unsettled::class.java)
        assertThat(bench.radio.readsOf(EVENT_VALUE)).isEqualTo(6)
    }

    @Test
    fun `a newest row rewritten in place before the clock is read again leaves the scan unsettled`() = runTest {
        val bench = bench()
        val ring = bench.ring(20)
        bench.radio.afterRead = { characteristic, ordinal ->
            if (characteristic == SYSTEM_TIME && ordinal == 1) assertThat(bench.rig.pump.bolusOnPump(2.0)).isTrue()
        }

        val scan = bench.scan(ScanFrom.Cursor(ring[19].sequence))

        assertThat(scan).isInstanceOf(HistoryScan.Unsettled::class.java)
        assertThat(bench.radio.readsOf(EVENT_VALUE)).isEqualTo(21 + 1)
        val after = bench.ring(2)
        assertThat(after[1]).isEqualTo(ring[0].copy(ringIndex = 1))
        assertThat(after[0].type).isEqualTo(BOLUS_DONE)
    }

    @Test
    fun `a backlog larger than one scan is reported and the next scan continues below it`() = runTest {
        val bench = bench(ScanLimits(maxRows = 10))
        val ring = bench.ring(26)
        val cursor = ring[25].sequence

        val first = bench.scan(ScanFrom.Cursor(cursor)).read()

        assertThat(first.rows).isEqualTo(ring.take(10))
        val backlog = first.end as ScanEnd.Backlog
        assertThat(bench.rig.pump.suspendOnPump(true)).isTrue()
        assertThat(bench.rig.pump.suspendOnPump(false)).isTrue()
        val added = bench.ring(3)
        assertThat(added[2].sequence).isEqualTo(ring[0].sequence)

        val second = bench.scan(ScanFrom.Resume(backlog.resume)).read()

        assertThat(second.rows.ids()).isEqualTo(added.take(2).ids() + ring.subList(10, 18).ids())
        val third = bench.scan(ScanFrom.Resume((second.end as ScanEnd.Backlog).resume)).read()
        assertThat(third.rows.ids()).isEqualTo(ring.subList(18, 25).ids())
        assertThat(third.end).isEqualTo(ScanEnd.ReachedCursor(ring[25].copy(ringIndex = 27)))
    }

    @Test
    fun `a resume point with a scan's worth of new rows above it is reported lost, and a scan from its cursor works`() = runTest {
        val bench = bench(ScanLimits(maxRows = 4))
        val ring = bench.ring(10)
        val cursor = ring[9].sequence
        val backlog = bench.scan(ScanFrom.Cursor(cursor)).read().end as ScanEnd.Backlog
        repeat(2) {
            assertThat(bench.rig.pump.suspendOnPump(true)).isTrue()
            assertThat(bench.rig.pump.suspendOnPump(false)).isTrue()
        }
        val added = bench.ring(4)

        assertThat(bench.scan(ScanFrom.Resume(backlog.resume))).isInstanceOf(HistoryScan.ResumeLost::class.java)

        val again = bench.scan(ScanFrom.Cursor(backlog.resume.cursor)).read()
        assertThat(again.rows).isEqualTo(added)
        assertThat(again.end).isInstanceOf(ScanEnd.Backlog::class.java)
    }

    @Test
    fun `a resume point whose head is newer than the pump's newest row is reported lost`() = runTest {
        val bench = bench(ScanLimits(maxRows = 4))
        val ring = bench.ring(10)
        val backlog = bench.scan(ScanFrom.Cursor(ring[9].sequence)).read().end as ScanEnd.Backlog

        val scan = bench.scan(ScanFrom.Resume(backlog.resume.copy(headSequence = ring[0].sequence + 100)))

        assertThat(scan).isInstanceOf(HistoryScan.ResumeLost::class.java)
    }

    @Test
    fun `the walk stops at its time budget and reports the backlog`() = runTest {
        val bench = bench(ScanLimits(walkMillis = 3_000))
        val ring = bench.ring(61)

        val read = bench.scan(ScanFrom.Cursor(ring[60].sequence)).read()

        assertThat(read.end).isInstanceOf(ScanEnd.Backlog::class.java)
        assertThat(read.rows.size).isIn(5..20)
        assertThat(read.rows).isEqualTo(ring.take(read.rows.size))
    }

    @Test
    fun `a clock read that fails returns no rows and leaves the link open`() = runTest {
        val bench = bench()
        val ring = bench.ring(11)
        bench.radio.rewrite = { characteristic, _, _ -> if (characteristic == SYSTEM_TIME) byteArrayOf(25, 0, 0) else null }

        val scan = bench.scan(ScanFrom.Cursor(ring[10].sequence))

        assertThat(scan).isInstanceOf(HistoryScan.ClockNotRead::class.java)
        assertThat(bench.rig.link.isReady).isTrue()
        assertThat(bench.rig.link.readStatus()).isInstanceOf(StatusRead.Read::class.java)
    }

    @Test
    fun `a phone clock set back while the pump's time is read gives a reading on the phone's new clock`() = runTest {
        val bench = bench()
        val ring = bench.ring(11)
        bench.radio.afterRead = { characteristic, ordinal -> if (characteristic == SYSTEM_TIME && ordinal == 1) bench.phoneSetBy = -3_600_000L }

        val read = bench.scan(ScanFrom.Cursor(ring[10].sequence)).read()

        val offset = Duration.between(wallClock(read.clock.phoneMillis), read.clock.pumpWallClock).toMillis()
        assertThat(offset).isIn(3_599_000L..3_601_000L)
        assertThat(read.clock.uncertaintyMillis).isAtLeast(0L)
    }

    @Test
    fun `the clock is read once and reported with the phone time of its time read`() = runTest {
        val bench = bench()
        val ring = bench.ring(11)
        assertThat(bench.rig.pump.driftClock(-95_000)).isTrue()

        val read = bench.scan(ScanFrom.Cursor(ring[10].sequence)).read()

        assertThat(bench.radio.readsOf(SYSTEM_TIME)).isEqualTo(1)
        val offset = Duration.between(wallClock(read.clock.phoneMillis), read.clock.pumpWallClock).toMillis()
        assertThat(offset).isIn(-96_000L..-94_000L)
    }

    /** As a date read just before the pump's midnight and a time read just after it would be. */
    @Test
    fun `a date that changed between the date and time reads is read again with the time`() = runTest {
        val bench = bench()
        val ring = bench.ring(11)
        bench.radio.rewrite = { characteristic, ordinal, body ->
            if (characteristic == SYSTEM_DATE && ordinal == 1) {
                val day = (YpsoClock.decodeDate(body) as YpsoDecoding.Ok).value.minusDays(1)
                byteArrayOf((day.year and 0xFF).toByte(), (day.year ushr 8).toByte(), day.monthValue.toByte(), day.dayOfMonth.toByte())
            } else if (characteristic == SYSTEM_TIME && ordinal == 1) byteArrayOf(0, 0, 0)
            else null
        }

        val read = bench.scan(ScanFrom.Cursor(ring[10].sequence)).read()

        assertThat(bench.radio.readsOf(SYSTEM_TIME)).isEqualTo(2)
        assertThat(Duration.between(wallClock(read.clock.phoneMillis), read.clock.pumpWallClock).abs().toMillis()).isAtMost(1_000L)
    }

    @Test
    fun `a selector write the pump refuses ends the scan and leaves the link open`() = runTest {
        val bench = bench()
        val ring = bench.ring(11)
        bench.radio.answerWrite = { if (it == EVENT_INDEX) GattWrite.Status(YpsoWriteStatus.VALUE_INVALID.code) else null }

        val scan = bench.scan(ScanFrom.Cursor(ring[10].sequence))

        assertThat(scan).isEqualTo(HistoryScan.SelectorNotWritten(EncryptedWrite.Refused(YpsoWriteStatus.VALUE_INVALID)))
        assertThat(bench.rig.link.isReady).isTrue()
    }

    @Test
    fun `a selector write with an unknown outcome ends the scan and closes the link`() = runTest {
        val bench = bench()
        val ring = bench.ring(11)
        bench.radio.answerWrite = { if (it == EVENT_INDEX) GattWrite.Status(UNLISTED_STATUS) else null }

        val scan = bench.scan(ScanFrom.Cursor(ring[10].sequence)) as HistoryScan.SelectorNotWritten

        assertThat(scan.write).isInstanceOf(EncryptedWrite.Unknown::class.java)
        assertThat(bench.rig.link.isReady).isFalse()
    }

    @Test
    fun `a row that does not decode ends the walk above it`() = runTest {
        val bench = bench()
        val ring = bench.ring(21)
        bench.radio.rewrite = { characteristic, ordinal, body ->
            if (characteristic == EVENT_VALUE && ordinal == 6) body.copyOf().also { it[4] = (it[4] + 1).toByte() } else null
        }

        val read = bench.scan(ScanFrom.Cursor(ring[20].sequence)).read()

        assertThat(read.rows).isEqualTo(ring.take(5))
        assertThat(read.end).isInstanceOf(ScanEnd.Unreadable::class.java)
        assertThat((read.end as ScanEnd.Unreadable).ringIndex).isEqualTo(5)
    }

    @Test
    fun `a pump restart that drops the link mid-scan ends the scan as not connected`() = runTest {
        val bench = bench()
        val ring = bench.ring(21)
        bench.radio.afterRead = { characteristic, ordinal -> if (characteristic == EVENT_VALUE && ordinal == 6) bench.rig.emulator.reboot() }

        assertThat(bench.scan(ScanFrom.Cursor(ring[20].sequence))).isEqualTo(HistoryScan.NotConnected)
    }

    @Test
    fun `a stalled read or write at any step ends at the scan's deadline and the next operation on the link works`() {
        val reads = (STEPS + LAST_READ).map { (characteristic, ordinal) -> "read $characteristic $ordinal" to { radio: ScanRadio -> radio.stall = { c, n -> c == characteristic && n == ordinal } } }
        val writes = listOf(1).map { ordinal -> "write $EVENT_INDEX $ordinal" to { radio: ScanRadio -> radio.stallWrite = { c, n -> c == EVENT_INDEX && n == ordinal } } }
        for ((step, stall) in reads + writes) runTest {
            val bench = bench(ScanLimits(deadlineMillis = 10_000))
            val ring = bench.ring(21)
            stall(bench.radio)
            val start = testScheduler.currentTime

            val scan = bench.scan(ScanFrom.Cursor(ring[20].sequence))

            assertWithMessage(step).that(scan).isEqualTo(HistoryScan.TimedOut)
            assertWithMessage(step).that(testScheduler.currentTime - start).isAtMost(10_000L)
            bench.radio.stall = { _, _ -> false }
            bench.radio.stallWrite = { _, _ -> false }
            if (!bench.rig.link.isReady) bench.reopen()
            assertWithMessage(step).that(bench.rig.link.readStatus()).isInstanceOf(StatusRead.Read::class.java)
            assertWithMessage(step).that(bench.scan(ScanFrom.Cursor(ring[20].sequence)).read().rows).isEqualTo(ring.take(20))
        }
    }

    @Test
    fun `a link closed after any step ends the scan as not connected`() {
        for ((characteristic, ordinal) in STEPS) runTest {
            val bench = bench()
            val ring = bench.ring(21)
            bench.radio.afterRead = { c, n -> if (c == characteristic && n == ordinal) bench.rig.emulator.breakLink() }

            assertWithMessage("$characteristic $ordinal").that(bench.scan(ScanFrom.Cursor(ring[20].sequence))).isEqualTo(HistoryScan.NotConnected)
        }
    }

    @Test
    fun `a link lost in the middle of a read ends the scan as not connected`() {
        for ((characteristic, ordinal) in STEPS) runTest {
            val bench = bench()
            val ring = bench.ring(21)
            bench.radio.afterFirstFrame = { c, n -> if (c == characteristic && n == ordinal) bench.rig.emulator.breakLink() }

            assertWithMessage("$characteristic $ordinal").that(bench.scan(ScanFrom.Cursor(ring[20].sequence))).isEqualTo(HistoryScan.NotConnected)
        }
    }

    @Test
    fun `a key the pump stops accepting after any step ends the scan as rejected and closes the link`() {
        for ((characteristic, ordinal) in STEPS) runTest {
            val bench = bench()
            val ring = bench.ring(21)
            bench.radio.afterRead = { c, n -> if (c == characteristic && n == ordinal) bench.rig.pump.expireKey() }

            assertWithMessage("$characteristic $ordinal").that(bench.scan(ScanFrom.Cursor(ring[20].sequence))).isEqualTo(HistoryScan.KeyRejected)
            assertThat(bench.rig.session.keyRejected).isTrue()
            assertThat(bench.rig.link.isReady).isFalse()
        }
    }

    @Test
    fun `a row that does not authenticate rejects the key and ends the scan`() = runTest {
        val bench = bench()
        val ring = bench.ring(21)
        bench.radio.damage = { characteristic, ordinal, sealed ->
            if (characteristic == EVENT_VALUE && ordinal == 6) sealed.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() } else null
        }

        assertThat(bench.scan(ScanFrom.Cursor(ring[20].sequence))).isEqualTo(HistoryScan.KeyRejected)
        assertThat(bench.rig.session.keyRejected).isTrue()
        assertThat(bench.rig.link.isReady).isFalse()
    }

    /** The pump is in Stop beforehand, so the restart adds no row and only the reboot counter shows it. */
    @Test
    fun `a pump restart and a reopened link after any step end the scan, and the next scan reads under the new counter`() {
        for ((characteristic, ordinal) in STEPS) runTest {
            val bench = bench()
            assertThat(bench.rig.pump.suspendOnPump(true)).isTrue()
            val ring = bench.ring(21)
            val before = bench.rig.session.rebootCounter!!
            bench.radio.afterRead = { c, n ->
                if (c == characteristic && n == ordinal) {
                    bench.rig.emulator.reboot()
                    launch(start = CoroutineStart.UNDISPATCHED) { bench.rig.open() }
                }
            }

            assertWithMessage("$characteristic $ordinal").that(bench.scan(ScanFrom.Cursor(ring[20].sequence))).isEqualTo(HistoryScan.PumpRestarted)

            bench.radio.afterRead = { _, _ -> }
            assertThat(bench.rig.link.isReady).isTrue()
            val read = bench.scan(ScanFrom.Cursor(ring[20].sequence)).read()
            assertThat(read.rebootCounter).isEqualTo(before + 1)
            assertThat(read.rows).isEqualTo(ring.take(20))
        }
    }

    @Test
    fun `a caller cancelled after any step leaves the link usable or closed, and the next scan works`() {
        for ((characteristic, ordinal) in STEPS) runTest {
            val bench = bench()
            val ring = bench.ring(21)
            var scanJob: Job? = null
            bench.radio.afterRead = { c, n -> if (c == characteristic && n == ordinal) scanJob!!.cancel() }

            val scan = async { bench.scan(ScanFrom.Cursor(ring[20].sequence)) }
            scanJob = scan
            scan.join()

            assertWithMessage("$characteristic $ordinal").that(scan.isCancelled).isTrue()
            bench.radio.afterRead = { _, _ -> }
            if (!bench.rig.link.isReady) bench.reopen()
            assertThat(bench.scan(ScanFrom.Cursor(ring[20].sequence)).read().rows).isEqualTo(ring.take(20))
        }
    }

    @Test
    fun `a cursor whose row is not in the ring ends the walk at the first older row`() = runTest {
        val bench = bench(ScanLimits(maxRows = 3000, walkMillis = Long.MAX_VALUE, deadlineMillis = Long.MAX_VALUE))
        val ring = bench.ring(600)
        val above = (0 until ring.lastIndex).first { ring[it].sequence - ring[it + 1].sequence > 1 }

        val read = bench.scan(ScanFrom.Cursor(ring[above].sequence - 1)).read()

        assertThat(read.rows).isEqualTo(ring.take(above + 1))
        assertThat(read.end).isEqualTo(ScanEnd.CursorMissing(ring[above + 1]))
    }

    @Test
    fun `a cursor newer than the newest row is reported as missing with no rows`() = runTest {
        val bench = bench()
        val newest = bench.ring(1).single()

        val read = bench.scan(ScanFrom.Cursor(newest.sequence + 5)).read()

        assertThat(read.rows).isEmpty()
        assertThat(read.end).isEqualTo(ScanEnd.CursorMissing(newest))
    }

    @Test
    fun `one scan of n rows costs n plus 5 session commits, and the whole ring reads to its end`() = runTest {
        val bench = bench(ScanLimits(maxRows = 3000, walkMillis = Long.MAX_VALUE, deadlineMillis = Long.MAX_VALUE))
        val ring = bench.ring(31)

        var commits = bench.rig.store.commits
        bench.scan(ScanFrom.Cursor(ring[30].sequence)).read()
        assertThat(bench.rig.store.commits - commits).isEqualTo(30 + 5)

        commits = bench.rig.store.commits
        val start = testScheduler.currentTime
        val whole = bench.scan(ScanFrom.Cursor(0)).read()
        val took = testScheduler.currentTime - start
        assertThat(whole.rows).hasSize(3000)
        assertThat(whole.end).isEqualTo(ScanEnd.CursorMissing(null))
        assertThat(bench.rig.store.commits - commits).isEqualTo(3000 + 8)
        assertThat(took).isGreaterThan(3000 * 4 * YpsoEmulatorBleTransport.FRAME_MILLIS)
    }

    private companion object {

        const val BOLUS_DONE = 2
        const val SQUARE_RUNNING = 1
        const val STOP_OR_RUN = 14
        const val TIME_SET = 13
        const val UNLISTED_STATUS = 0x0E

        /** A read in each phase but the last: the count, a row, the clock. */
        val STEPS = listOf(EVENT_COUNT to 1, EVENT_VALUE to 6, SYSTEM_DATE to 1, SYSTEM_TIME to 1)

        /** The last read of a scan to the 21st row: the cursor's row. */
        val LAST_READ = EVENT_VALUE to 21

        fun select(index: Int): ByteArray = (YpsoCommands.selectEvent(index) as YpsoEncoding.Ok).value

        fun wallClock(phoneMillis: Long): LocalDateTime = LocalDateTime.ofInstant(Instant.ofEpochMilli(phoneMillis), ZoneOffset.UTC)
    }
}
