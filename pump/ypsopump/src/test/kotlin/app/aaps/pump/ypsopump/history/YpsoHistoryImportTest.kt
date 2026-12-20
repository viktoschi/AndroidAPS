package app.aaps.pump.ypsopump.history

import app.aaps.core.data.model.TE
import app.aaps.core.interfaces.pump.PumpSync
import app.aaps.core.interfaces.pump.emulator.EmulatorSpeed
import app.aaps.pump.ypsopump.Rig
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.BOLUS_STATUS
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.EVENT_COUNT
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.EVENT_INDEX
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.EVENT_VALUE
import app.aaps.pump.ypsopump.protocol.YpsoChecksum
import app.aaps.pump.ypsopump.protocol.YpsoDecoding
import app.aaps.pump.ypsopump.protocol.YpsoHistory
import app.aaps.pump.ypsopump.protocol.YpsoWriteStatus
import app.aaps.pump.ypsopump.protocol.ble.GattWrite
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.LocalDateTime
import java.time.ZoneOffset

/**
 * The history command against the emulated pump, in virtual time: the driver's scan, the ledger on a Room database in
 * a file, and AAPS as [FakeAaps] holds records by what [PumpSync] documents. Each test reads status and then history,
 * as the queue runs the status command and the history command it queued.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class YpsoHistoryImportTest {

    private val context = RuntimeEnvironment.getApplication()
    private val phones = mutableListOf<HistoryPhone>()

    @After
    fun tearDown() {
        phones.forEach { it.close() }
        context.deleteDatabase(FILE)
    }

    private suspend fun TestScope.phone(limits: ScanLimits = ScanLimits()): HistoryPhone =
        HistoryPhone(this, context, FILE, limits).also { phones += it }.also { it.pair() }

    /** Anchored: a first command imports nothing older than itself. */
    private suspend fun TestScope.anchored(limits: ScanLimits = ScanLimits()): HistoryPhone = phone(limits).also {
        assertThat(it.read()).isEqualTo(HistoryOutcome.Read(0, true))
    }

    private fun assertNear(what: String, actual: Long, expected: Long) =
        assertWithMessage(what).that(actual - expected).isIn(-1_000L..1_000L)

    private fun HistoryPhone.pumpWall(): LocalDateTime = LocalDateTime.ofEpochSecond(Math.floorDiv(now(), 1000L), 0, ZoneOffset.UTC)

    // Issue 14's scenarios, on the JVM: the scenario harness has no YpsoPump adapter yet.

    @Test
    fun `aBolusGivenOnThePumpIsImported - once, at its time, with what the pump gave`() = runTest {
        val phone = anchored()
        val at = phone.bolus(1.5)

        phone.read()
        phone.read()

        val bolus = phone.aaps.boluses.values.single()
        assertThat(bolus.amount).isEqualTo(1.5)
        assertNear("bolus time", bolus.timestamp, at)
        assertThat(phone.aaps.created.count { it.first == "bolus" }).isEqualTo(1)
        assertThat(phone.ledger.unhandled(phone.serial)).isEmpty()
    }

    @Test
    fun `a bolus given on a pump just paired is imported, however long after it its history is read`() = runTest {
        val phone = phone()
        phone.aaps.connectNewPump()
        assertThat(phone.read()).isEqualTo(HistoryOutcome.Read(0, true))
        delay(20 * 60_000L)
        val at = phone.bolus(1.5)
        delay(10 * 60_000L)

        phone.read()

        val bolus = phone.aaps.boluses.values.single()
        assertThat(bolus.amount).isEqualTo(1.5)
        assertNear("bolus time", bolus.timestamp, at)
        assertThat(phone.alerts.posted).isEmpty()
    }

    @Test
    fun `aSuspendOnThePumpIsRecorded - a Stop is a zero temporary basal of type PUMP_SUSPEND and Run ends it`() = runTest {
        val phone = anchored()
        val stoppedAt = phone.now()
        assertThat(phone.rig.pump.suspendOnPump(true)).isTrue()
        phone.read()

        val stop = phone.aaps.basals.values.single()
        assertThat(stop.type).isEqualTo(PumpSync.TemporaryBasalType.PUMP_SUSPEND)
        assertThat(stop.rate).isEqualTo(0.0)
        assertThat(stop.absolute).isTrue()
        assertNear("stop time", stop.timestamp, stoppedAt)
        assertThat(stop.endId).isNull()

        delay(10 * 60_000L)
        val ranAt = phone.now()
        assertThat(phone.rig.pump.suspendOnPump(false)).isTrue()
        phone.read()

        assertThat(phone.aaps.basals.values.single()).isSameInstanceAs(stop)
        assertNear("stop end", stop.timestamp + stop.duration, ranAt)
        assertThat(stop.endId).isNotNull()
    }

    @Test
    fun `aBolusWithThePumpClockOffIsStoredAtItsTime - the import does not depend on the pump clock, which is only reported`() = runTest {
        val phone = anchored()
        assertThat(phone.rig.pump.driftClock(20 * 60_000L)).isTrue()
        phone.read()
        assertThat(phone.alerts.clock).containsExactly(20L)

        val at = phone.bolus(1.0)
        phone.read()
        phone.read()

        assertNear("bolus time", phone.aaps.boluses.values.single().timestamp, at)
        assertThat(phone.alerts.clock).containsExactly(20L)

        assertThat(phone.rig.pump.driftClock(-20 * 60_000L)).isTrue()
        phone.read()
        assertThat(phone.alerts.clock).containsExactly(20L, null).inOrder()
        assertThat(phone.rig.pump.driftClock(-25 * 60_000L)).isTrue()
        val behind = phone.bolus(1.1)
        phone.read()
        assertThat(phone.alerts.clock).containsExactly(20L, null, -25L).inOrder()
        assertNear("bolus time", phone.aaps.boluses.values.last().timestamp, behind)
        assertThat(phone.aaps.boluses).hasSize(2)
    }

    @Test
    fun `a bolus finishing after its running row was seen is imported once, with its final amount`() = runTest {
        val phone = anchored()
        phone.rig.pump.speed = EmulatorSpeed.REAL
        val at = phone.now()
        assertThat(phone.rig.pump.bolusOnPump(20.0)).isTrue()
        phone.read()
        assertThat(phone.rig.emulator.state().bolusRunning).isTrue()
        assertThat(phone.aaps.boluses).isEmpty()

        phone.awaitPump { !it.bolusRunning }
        phone.read()
        phone.read()

        val bolus = phone.aaps.boluses.values.single()
        assertThat(bolus.amount).isEqualTo(20.0)
        assertNear("bolus time", bolus.timestamp, at)
        assertThat(phone.alerts.posted).isEmpty()
    }

    @Test
    fun `a bolus a Stop cut short is imported with what it gave`() = runTest {
        val phone = anchored()
        phone.rig.pump.speed = EmulatorSpeed.REAL
        assertThat(phone.rig.pump.bolusOnPump(10.0)).isTrue()
        delay(3_000)
        assertThat(phone.rig.pump.suspendOnPump(true)).isTrue()
        phone.read()

        val given = phone.aaps.boluses.values.single().amount
        assertThat(given).isGreaterThan(0.0)
        assertThat(given).isLessThan(10.0)
        assertThat(phone.aaps.basals.values.single().type).isEqualTo(PumpSync.TemporaryBasalType.PUMP_SUSPEND)
    }

    @Test
    fun `a temporary basal ending early corrects the record of its start, and one ending by its clock keeps it`() = runTest {
        val phone = anchored()
        val at = phone.now()
        assertThat(phone.rig.pump.tempBasalOnPump(150, 60)).isTrue()
        phone.read()
        val basal = phone.aaps.basals.values.single()
        assertThat(basal.rate).isEqualTo(150.0)
        assertThat(basal.absolute).isFalse()
        assertThat(basal.duration).isEqualTo(60 * 60_000L)
        assertNear("start", basal.timestamp, at)

        delay(10 * 60_000L + 30_000L)
        val stoppedAt = phone.now()
        assertThat(phone.rig.pump.suspendOnPump(true)).isTrue()
        phone.read()

        assertThat(phone.aaps.basals.values.first()).isSameInstanceAs(basal)
        assertNear("ended at the Stop", basal.timestamp + basal.duration, stoppedAt)
        assertThat(phone.aaps.basals.values.map { it.type }).containsExactly(PumpSync.TemporaryBasalType.NORMAL, PumpSync.TemporaryBasalType.PUMP_SUSPEND).inOrder()

        assertThat(phone.rig.pump.suspendOnPump(false)).isTrue()
        assertThat(phone.rig.pump.tempBasalOnPump(50, 30)).isTrue()
        phone.read()
        delay(30 * 60_000L + 1_000L)
        phone.read()
        assertThat(phone.aaps.basals.values.last().duration).isEqualTo(30 * 60_000L)
        assertThat(phone.aaps.created.count { it.first == "basal" }).isEqualTo(3)
    }

    @Test
    fun `a square bolus running when the pump is first read is in AAPS from that read, and its end corrects that record across a restart of the app`() = runTest {
        val phone = phone()
        val squareAt = phone.now()
        assertThat(phone.rig.pump.squareBolusOnPump(3.0, 180)).isTrue()
        phone.read()
        val square = phone.aaps.extended.values.single()
        assertThat(square.amount).isEqualTo(3.0)
        assertThat(square.duration).isEqualTo(180 * 60_000L)
        assertNear("square", square.timestamp, squareAt)

        delay(10_000L)
        assertThat(phone.rig.pump.tempBasalOnPump(50, 30)).isTrue()
        phone.read()
        phone.restartProcess()
        delay(60 * 60_000L)
        assertThat(phone.rig.pump.suspendOnPump(true)).isTrue()
        phone.read()

        assertThat(phone.aaps.extended.values.single()).isSameInstanceAs(square)
        assertThat(square.amount).isEqualTo(1.08)
        assertThat(square.duration).isEqualTo(60 * 60_000L)
        assertThat(phone.alerts.posted).isEmpty()
    }

    @Test
    fun `a square bolus seen in a backlog is in AAPS at once`() = runTest {
        val phone = anchored(ScanLimits(maxRows = 10))
        repeat(8) {
            assertThat(phone.rig.pump.suspendOnPump(true)).isTrue()
            assertThat(phone.rig.pump.suspendOnPump(false)).isTrue()
        }
        assertThat(phone.rig.pump.squareBolusOnPump(1.0, 60)).isTrue()

        phone.read()
        assertThat(phone.ledger.next(phone.serial)).isInstanceOf(ScanFrom.Resume::class.java)
        val square = phone.aaps.extended.values.single()
        assertThat(square.amount).isEqualTo(1.0)
        assertThat(square.duration).isEqualTo(60 * 60_000L)
        phone.readAll()
        assertThat(phone.aaps.extended.values.single()).isSameInstanceAs(square)
    }

    @Test
    fun `a running square bolus whose bolus status does not read waits for the next history read`() = runTest {
        val phone = anchored()
        assertThat(phone.rig.pump.squareBolusOnPump(1.0, 30)).isTrue()
        phone.radio!!.rewrite = { characteristic, _, body -> if (characteristic == BOLUS_STATUS) body.copyOf().also { it[1] = (it[1] + 1).toByte() } else null }

        assertThat(phone.read()).isEqualTo(HistoryOutcome.Read(0, false))
        assertThat(phone.aaps.extended).isEmpty()

        phone.radio!!.rewrite = { _, _, _ -> null }
        assertThat(phone.read()).isEqualTo(HistoryOutcome.Read(1, true))
        assertThat(phone.aaps.extended.values.single().amount).isEqualTo(1.0)
    }

    @Test
    fun `a combination bolus whose slow block reads state 2 is in AAPS as running from that read`() = runTest {
        val phone = anchored()
        assertThat(phone.rig.pump.combinationBolusOnPump(1.0, 0.3, 30)).isTrue()
        phone.radio!!.rewrite = { characteristic, _, body ->
            if (characteristic == BOLUS_STATUS) YpsoChecksum.append(body.copyOf(42).also { it[13] = 2 }) else null
        }

        assertThat(phone.read()).isEqualTo(HistoryOutcome.Read(1, true))

        assertThat(phone.aaps.boluses.values.single().amount).isEqualTo(0.3)
        val extended = phone.aaps.extended.values.single()
        assertThat(extended.amount).isWithin(1e-9).of(0.7)
        assertThat(extended.duration).isEqualTo(30 * 60_000L)
    }

    @Test
    fun `a running square row whose slow block reads idle at its first read is recorded at the next read`() = runTest {
        val phone = anchored()
        val squareAt = phone.now()
        assertThat(phone.rig.pump.squareBolusOnPump(2.0, 90)).isTrue()
        phone.radio!!.rewrite = idleBolusStatus

        assertThat(phone.read()).isEqualTo(HistoryOutcome.Read(0, false))
        assertThat(phone.aaps.extended).isEmpty()

        phone.radio!!.rewrite = { _, _, _ -> null }
        assertThat(phone.read()).isEqualTo(HistoryOutcome.Read(1, true))
        val square = phone.aaps.extended.values.single()
        assertThat(square.amount).isEqualTo(2.0)
        assertThat(square.duration).isEqualTo(90 * 60_000L)
        assertNear("square", square.timestamp, squareAt)
    }

    @Test
    fun `a running square row whose slow block still reads idle a minute after its time is ignored, and the read completes`() = runTest {
        val phone = anchored()
        assertThat(phone.rig.pump.squareBolusOnPump(2.0, 90)).isTrue()
        phone.radio!!.rewrite = idleBolusStatus
        assertThat(phone.read()).isEqualTo(HistoryOutcome.Read(0, false))

        delay(60_000L)
        assertThat(phone.read()).isEqualTo(HistoryOutcome.Read(1, true))
        assertThat(phone.aaps.extended).isEmpty()
        assertThat(phone.alerts.posted).isEmpty()
    }

    /** Both blocks idle, as the pump's bolus status reads while no bolus runs. */
    private val idleBolusStatus: (YpsoCharacteristic, Int, ByteArray) -> ByteArray? =
        { characteristic, _, body -> if (characteristic == BOLUS_STATUS) YpsoChecksum.append(ByteArray(body.size - YpsoChecksum.SIZE)) else null }

    @Test
    fun `an alarm row in the event ring becomes a matching therapy event at its time`() = runTest {
        val phone = anchored()
        val at = phone.now()
        assertThat(phone.rig.pump.suspendOnPump(true)).isTrue()
        phone.radio!!.rewrite = { characteristic, _, body ->
            if (characteristic == EVENT_VALUE) {
                val row = (YpsoHistory.decodeRow(body) as? YpsoDecoding.Ok)?.value
                if (row?.type == 14) HistoryPhone.encode(row.copy(type = 101)) else null
            } else null
        }
        phone.read()

        val event = phone.aaps.events.filter { it.type == TE.Type.BATTERY_EMPTY }.single()
        assertNear("alarm time", event.timestamp, at)
        assertThat(event.pumpId).isNotNull()
    }

    private fun HistoryPhone.rewriteStopRow(type: Int, value1: Int = 0, value2: Int = 0) {
        radio!!.rewrite = { characteristic, _, body ->
            if (characteristic == EVENT_VALUE) {
                val row = (YpsoHistory.decodeRow(body) as? YpsoDecoding.Ok)?.value
                if (row != null && row.type == 14 && row.value1 == 3) HistoryPhone.encode(row.copy(type = type, value1 = value1, value2 = value2))
                else null
            } else null
        }
    }

    @Test
    fun `a cannula priming row becomes the priming note`() = runTest {
        val phone = anchored()
        val at = phone.now()
        assertThat(phone.rig.pump.suspendOnPump(true)).isTrue()
        phone.rewriteStopRow(type = 25, value1 = 100, value2 = 2)
        phone.read()

        assertThat(phone.aaps.events.map { it.type to it.note }).containsExactly(TE.Type.NOTE to HistoryPhone.PRIMING)
        phone.aaps.events.forEach { assertNear("event", it.timestamp, at) }
    }

    @Test
    fun `a battery removal row becomes a therapy note`() = runTest {
        val phone = anchored()
        val at = phone.now()
        assertThat(phone.rig.pump.suspendOnPump(true)).isTrue()
        phone.rewriteStopRow(type = 24)
        phone.read()

        assertThat(phone.aaps.events.map { it.type to it.note }).containsExactly(TE.Type.NOTE to "Pump battery removed")
        phone.aaps.events.forEach { assertNear("event", it.timestamp, at) }
    }

    @Test
    fun `a delivery status change row becomes a pump started or stopped event`() = runTest {
        val phone = anchored()
        val at = phone.now()
        assertThat(phone.rig.pump.suspendOnPump(true)).isTrue()
        phone.rewriteStopRow(type = 150, value1 = 3)
        phone.read()

        assertThat(phone.aaps.events.map { it.type to it.note }).containsExactly(TE.Type.PUMP_STOPPED to null)
        phone.aaps.events.forEach { assertNear("event", it.timestamp, at) }
    }

    @Test
    fun `a cartridge change and its priming are therapy events at their time`() = runTest {
        val phone = anchored()
        assertThat(phone.rig.pump.suspendOnPump(true)).isTrue()
        val at = phone.now()
        assertThat(phone.rig.pump.changeCartridge(150.0)).isTrue()
        assertThat(phone.rig.pump.suspendOnPump(false)).isTrue()
        phone.read()

        assertThat(phone.aaps.events.map { it.type to it.note }).containsExactly(TE.Type.INSULIN_CHANGE to null, TE.Type.NOTE to HistoryPhone.PRIMING).inOrder()
        phone.aaps.events.forEach { assertNear("event", it.timestamp, at) }
    }

    @Test
    fun `a finished total the pump changes corrects the same record, and a bolus the user removed stays removed`() = runTest {
        val phone = anchored()
        phone.bolus(2.0)
        phone.read()
        val (id, bolus) = phone.aaps.boluses.entries.single()
        val sequence = id and 0xFFFF_FFFFL

        phone.rewriteRow(sequence) { it.copy(value1 = 150) }
        phone.read()
        assertThat(phone.aaps.boluses.values.single()).isSameInstanceAs(bolus)
        assertThat(bolus.amount).isEqualTo(1.5)

        phone.aaps.remove(id)
        phone.rewriteRow(sequence) { it.copy(value1 = 120) }
        phone.read()
        phone.read()

        assertThat(phone.aaps.boluses).hasSize(1)
        assertThat(bolus.amount).isEqualTo(1.2)
        assertThat(phone.aaps.validBoluses).isEmpty()
        assertThat(phone.aaps.created).hasSize(1)
        assertThat(phone.alerts.posted).isEmpty()
    }

    @Test
    fun `a row rewritten into another meaning leaves the record as it was and is reported`() = runTest {
        val phone = anchored()
        phone.bolus(2.0)
        phone.read()
        val (id, bolus) = phone.aaps.boluses.entries.single()

        phone.rewriteRow(id and 0xFFFF_FFFFL) { it.copy(type = 10, value1 = 150, value2 = 30) }
        phone.read()
        phone.read()

        assertThat(bolus.amount).isEqualTo(2.0)
        assertThat(bolus.valid).isTrue()
        assertThat(phone.aaps.basals).isEmpty()
        assertThat(phone.alerts.raised(HistoryProblem.ROW_NOT_TAKEN)).isEqualTo(1)
        assertThat(phone.ledger.unhandled(phone.serial)).isEmpty()
    }

    @Test
    fun `a bolus AAPS does not take is reported once, and the next one again`() = runTest {
        val phone = anchored()
        phone.aaps.registeredFrom = Long.MAX_VALUE
        phone.bolus(1.0)
        phone.read()
        phone.read()
        assertThat(phone.aaps.boluses).isEmpty()
        assertThat(phone.alerts.raised(HistoryProblem.ROW_NOT_TAKEN)).isEqualTo(1)

        phone.bolus(1.0)
        phone.read()
        assertThat(phone.alerts.raised(HistoryProblem.ROW_NOT_TAKEN)).isEqualTo(2)
        assertThat(phone.ledger.unhandled(phone.serial)).isEmpty()
        assertThat(phone.status()).isInstanceOf(app.aaps.pump.ypsopump.link.StatusRead.Read::class.java)
        assertThat(phone.driver.isConfigured).isTrue()
    }

    @Test
    fun `a dose without a time is never imported, and the user is told once`() = runTest {
        val phone = anchored()
        phone.bolus(1.0)
        phone.bolus(1.2)
        assertThat(phone.rig.pump.driftClock(-2 * 3_600_000L)).isTrue()
        phone.read()
        phone.read()

        assertThat(phone.aaps.boluses).isEmpty()
        assertThat(phone.alerts.raised(HistoryProblem.ROW_WITHOUT_TIME)).isEqualTo(1)
        assertThat(phone.ledger.unhandled(phone.serial)).isEmpty()
    }

    @Test
    fun `a clock set forward, set back over a repeated hour and set right leaves every dose at its real time`() = runTest {
        val phone = anchored()
        val times = mutableListOf<Long>()
        times += phone.bolus(1.0)
        delay(5 * 60_000L)
        phone.rig.pump.setClockOnPump(phone.pumpWall().plusHours(2))
        times += phone.bolus(1.1)
        delay(5 * 60_000L)
        phone.rig.pump.setClockOnPump(phone.pumpWall().plusHours(2).minusHours(3))
        times += phone.bolus(1.2)
        delay(5 * 60_000L)
        phone.rig.pump.setClockOnPump(phone.pumpWall())
        times += phone.bolus(1.3)

        phone.read()

        val boluses = phone.aaps.boluses.values.toList()
        assertThat(boluses.map { it.amount }).containsExactly(1.0, 1.1, 1.2, 1.3).inOrder()
        boluses.zip(times).forEach { (bolus, at) -> assertNear("bolus ${bolus.amount}", bolus.timestamp, at) }
        assertThat(phone.alerts.clock).isEmpty()
    }

    @Test
    fun `a backlog larger than one read comes in over several commands, once, across a process that died between record and import`() = runTest {
        val phone = anchored(ScanLimits(maxRows = 10))
        repeat(20) {
            assertThat(phone.rig.pump.suspendOnPump(true)).isTrue()
            assertThat(phone.rig.pump.suspendOnPump(false)).isTrue()
        }
        val boluses = listOf(phone.bolus(1.0), phone.bolus(1.1), phone.bolus(1.2))

        phone.aaps.throwing = IllegalStateException("the process died")
        assertThat(phone.read()).isInstanceOf(HistoryOutcome.NotRead::class.java)
        assertThat(phone.ledger.unhandled(phone.serial)).isNotEmpty()

        phone.restartProcess()
        phone.aaps.throwing = null
        phone.aaps.afterBolus = IllegalStateException("the process died after AAPS stored the bolus")
        assertThat(phone.read()).isInstanceOf(HistoryOutcome.NotRead::class.java)
        phone.restartProcess()
        phone.aaps.afterBolus = null
        val outcomes = phone.readAll()

        assertThat(outcomes.size).isAtLeast(2)
        assertThat(phone.aaps.boluses.values.map { it.amount }).containsExactly(1.0, 1.1, 1.2).inOrder()
        phone.aaps.boluses.values.zip(boluses).forEach { (bolus, at) -> assertNear("bolus", bolus.timestamp, at) }
        assertThat(phone.aaps.basals).hasSize(20)
        assertThat(phone.aaps.basals.values.map { it.duration }.filter { it > 1_000L }).isEmpty()
        val created = phone.aaps.created.map { it.second }
        assertThat(created).containsNoDuplicates()
        assertThat(phone.ledger.unhandled(phone.serial)).isEmpty()
        assertThat(phone.alerts.raised(HistoryProblem.ROW_NOT_TAKEN)).isEqualTo(0)
    }

    @Test
    fun `a stalled read ends within the scan's bound, and the next command runs`() = runTest {
        val phone = anchored()
        phone.bolus(1.0)
        assertThat(phone.status()).isInstanceOf(app.aaps.pump.ypsopump.link.StatusRead.Read::class.java)
        phone.radio!!.stall = { characteristic, _ -> characteristic == EVENT_VALUE }

        val began = currentTime
        val outcome = phone.driver.readHistory(phone.serial, phone.sync)

        assertThat(outcome).isInstanceOf(HistoryOutcome.NotRead::class.java)
        assertThat(currentTime - began).isAtMost(ScanLimits().deadlineMillis)
        phone.radio!!.stall = { _, _ -> false }
        phone.read()
        assertThat(phone.aaps.boluses).hasSize(1)
    }

    @Test
    fun `a ring that is no longer the one stored is reported once, and nothing older is imported`() = runTest {
        val phone = anchored()
        phone.bolus(1.0)
        phone.read()
        val pump = phone.ledger.pumpState(phone.serial)!!
        phone.database.ledgerDao().pruneGenerationFrom(phone.serial, pump.generation, pump.cursor)
        phone.bolus(1.1)

        phone.read()
        phone.read()

        assertThat(phone.alerts.raised(HistoryProblem.GENERATION_CHANGED)).isEqualTo(1)
        assertThat(phone.aaps.boluses.values.map { it.amount }).containsExactly(1.0)
        val after = phone.bolus(1.2)
        phone.read()
        assertThat(phone.aaps.boluses.values.map { it.amount }).containsExactly(1.0, 1.2).inOrder()
        assertThat(phone.aaps.boluses.keys.last() ushr 32).isEqualTo(2L)
        assertNear("bolus", phone.aaps.boluses.values.last().timestamp, after)
    }

    @Test
    fun `a bolus the pump gives at the first read, too deep below the newest row to be read, is told to the user`() = runTest {
        val phone = phone(ScanLimits(maxRows = 2))
        assertThat(phone.rig.pump.squareBolusOnPump(3.0, 180)).isTrue()
        repeat(3) {
            assertThat(phone.rig.pump.tempBasalOnPump(50, 15)).isTrue()
            delay(16 * 60_000L)
        }
        phone.read()

        assertThat(phone.alerts.raised(HistoryProblem.BOLUS_BELOW_ANCHOR)).isEqualTo(1)
    }

    @Test
    fun `a row that does not decode is reported once and cleared once it reads again`() = runTest {
        val phone = anchored()
        val anchor = (phone.ledger.next(phone.serial) as ScanFrom.Cursor).sequence
        repeat(3) {
            assertThat(phone.rig.pump.suspendOnPump(true)).isTrue()
            assertThat(phone.rig.pump.suspendOnPump(false)).isTrue()
        }
        val broken = anchor + 2
        phone.radio!!.rewrite = { characteristic, _, body ->
            if (characteristic == EVENT_VALUE && HistoryPhone.sequenceOf(body) == broken) body.copyOf().also { it[4] = (it[4] + 1).toByte() } else null
        }
        phone.read()
        phone.read()
        assertThat(phone.alerts.raised(HistoryProblem.UNREADABLE_ROW)).isEqualTo(1)
        assertThat(phone.aaps.basals).hasSize(2)

        phone.radio!!.rewrite = { _, _, _ -> null }
        phone.read()
        assertThat(phone.alerts.cleared).isEqualTo(1)
        assertThat(phone.aaps.basals).hasSize(3)
    }

    @Test
    fun `history unread for more than the bound is reported once, without refusing anything, and cleared by a read`() = runTest {
        val phone = anchored()
        phone.radio!!.answerWrite = { if (it == EVENT_INDEX) GattWrite.Status(YpsoWriteStatus.VALUE_INVALID.code) else null }
        repeat(8) {
            assertThat(phone.read()).isInstanceOf(HistoryOutcome.NotRead::class.java)
            delay(5 * 60_000L)
        }
        assertThat(phone.alerts.raised(HistoryProblem.NOT_READ)).isEqualTo(1)
        assertThat(phone.driver.isConfigured).isTrue()
        assertThat(phone.driver.problem.value).isNull()

        phone.radio!!.answerWrite = { null }
        assertThat(phone.read()).isInstanceOf(HistoryOutcome.Read::class.java)
        assertThat(phone.alerts.cleared).isEqualTo(1)
    }

    @Test
    fun `a problem that cannot go stays on the alert for a day, then the alert is taken back`() = runTest {
        val phone = anchored()
        phone.aaps.registeredFrom = Long.MAX_VALUE
        phone.bolus(1.0)
        phone.read()
        phone.read()
        assertThat(phone.alerts.raised(HistoryProblem.ROW_NOT_TAKEN)).isEqualTo(1)
        assertThat(phone.alerts.cleared).isEqualTo(0)

        delay(15 * 60_000L + 1_000L)
        phone.read()
        assertThat(phone.alerts.cleared).isEqualTo(0)

        delay(24 * 3_600_000L)
        phone.read()
        assertThat(phone.alerts.cleared).isEqualTo(1)
    }

    @Test
    fun `the clock is reported off beyond five minutes, either way, and not within them`() = runTest {
        val phone = anchored()
        assertThat(phone.rig.pump.driftClock(4 * 60_000L)).isTrue()
        phone.read()
        assertThat(phone.alerts.clock).isEmpty()
        assertThat(phone.rig.pump.driftClock(-8 * 60_000L)).isTrue()
        phone.read()
        assertThat(phone.alerts.clock).isEmpty()
        assertThat(phone.rig.pump.driftClock(-2 * 60_000L)).isTrue()
        phone.read()
        assertThat(phone.alerts.clock).containsExactly(-6L)
    }

    @Test
    fun `a scan the ring moved under is scanned again in the same command`() = runTest {
        val phone = anchored()
        phone.bolus(1.0)
        var moved = false
        phone.radio!!.afterRead = { characteristic, _ ->
            if (characteristic == EVENT_VALUE && !moved) {
                moved = true
                phone.rig.pump.suspendOnPump(true)
            }
        }

        assertThat(phone.read()).isInstanceOf(HistoryOutcome.Read::class.java)

        assertThat(moved).isTrue()
        assertThat(phone.aaps.boluses).hasSize(1)
        assertThat(phone.aaps.basals).hasSize(1)
    }

    @Test
    fun `a command stops importing after its time and the next one goes on`() = runTest {
        val phone = anchored()
        repeat(4) {
            assertThat(phone.rig.pump.suspendOnPump(true)).isTrue()
            assertThat(phone.rig.pump.suspendOnPump(false)).isTrue()
        }
        phone.aaps.beforeCall = { delay(25_000L) }

        assertThat(phone.read()).isEqualTo(HistoryOutcome.Read(3, false))
        phone.aaps.beforeCall = {}
        assertThat(phone.read()).isEqualTo(HistoryOutcome.Read(5, true))
        assertThat(phone.aaps.basals).hasSize(4)
    }

    @Test
    fun `a row that stays waiting after its import does not hold the command`() = runTest {
        val phone = anchored()
        phone.bolus(1.0)
        phone.aaps.beforeCall = {
            val row = phone.ledger.unhandled(phone.serial).single()
            val stored = phone.ledger.storedRow(row.key)!!
            phone.database.ledgerDao().update(listOf(stored.copy(revision = stored.revision + 1)))
        }

        assertThat(phone.read()).isEqualTo(HistoryOutcome.Read(1, false))
        assertThat(phone.ledger.unhandled(phone.serial)).hasSize(1)
    }

    @Test
    fun `a bolus that gave nothing makes no record, and a square bolus ended in its first minute is a bolus that one started right after it does not cut`() = runTest {
        val phone = anchored()
        phone.rig.pump.speed = EmulatorSpeed.REAL
        assertThat(phone.rig.pump.bolusOnPump(5.0)).isTrue()
        assertThat(phone.rig.pump.suspendOnPump(true)).isTrue()
        assertThat(phone.rig.pump.suspendOnPump(false)).isTrue()
        assertThat(phone.rig.pump.tempBasalOnPump(150, 30)).isTrue()
        val firstAt = phone.now()
        assertThat(phone.rig.pump.squareBolusOnPump(1.0, 30)).isTrue()
        delay(20_000L)
        assertThat(phone.rig.pump.suspendOnPump(true)).isTrue()
        assertThat(phone.rig.pump.suspendOnPump(false)).isTrue()
        val secondAt = phone.now()
        assertThat(phone.rig.pump.squareBolusOnPump(1.0, 30)).isTrue()

        assertThat(phone.read()).isEqualTo(HistoryOutcome.Read(8, true))

        val first = phone.aaps.boluses.values.single()
        assertThat(first.amount).isEqualTo(0.09)
        assertNear("first square", first.timestamp, firstAt)
        val second = phone.aaps.validExtended.single()
        assertThat(second.amount).isEqualTo(1.0)
        assertThat(second.duration).isEqualTo(30 * 60_000L)
        assertNear("second square", second.timestamp, secondAt)
        assertThat(phone.aaps.basals.values.map { it.type }).containsExactly(
            PumpSync.TemporaryBasalType.PUMP_SUSPEND, PumpSync.TemporaryBasalType.NORMAL, PumpSync.TemporaryBasalType.PUMP_SUSPEND
        ).inOrder()
        assertThat(phone.alerts.posted).isEmpty()
    }

    @Test
    fun `a square bolus AAPS held as running that ends in its first minute becomes a bolus of what it gave, with nothing left running`() = runTest {
        val phone = anchored()
        val at = phone.now()
        assertThat(phone.rig.pump.squareBolusOnPump(1.0, 30)).isTrue()
        phone.read()
        assertThat(phone.aaps.extendedAt(phone.now())).isNotNull()

        delay(20_000L)
        assertThat(phone.rig.pump.suspendOnPump(true)).isTrue()
        phone.read()

        val bolus = phone.aaps.validBoluses.single()
        assertThat(bolus.amount).isEqualTo(0.09)
        assertNear("bolus time", bolus.timestamp, at)
        assertThat(phone.aaps.extendedAt(phone.now())).isNull()
        assertThat(phone.aaps.validExtended).isEmpty()
        assertThat(phone.alerts.posted).isEmpty()
    }

    @Test
    fun `a combination bolus AAPS held as running that ends in its first minute becomes one bolus of all it gave, with nothing left running`() = runTest {
        val phone = anchored()
        val at = phone.now()
        assertThat(phone.rig.pump.combinationBolusOnPump(1.0, 0.3, 30)).isTrue()
        phone.read()
        assertThat(phone.aaps.extendedAt(phone.now())).isNotNull()
        val sequence = phone.aaps.extended.keys.single() and 0xFFFF_FFFFL

        delay(20_000L)
        assertThat(phone.rig.pump.suspendOnPump(true)).isTrue()
        phone.rewriteRow(sequence) { it.copy(value1 = 36) }
        phone.read()

        val bolus = phone.aaps.validBoluses.single()
        assertThat(bolus.amount).isEqualTo(0.36)
        assertNear("bolus time", bolus.timestamp, at)
        assertThat(phone.aaps.extendedAt(phone.now())).isNull()
        assertThat(phone.aaps.validExtended).isEmpty()
        assertThat(phone.alerts.posted).isEmpty()
    }

    @Test
    fun `a first-minute bolus AAPS does not take leaves the running record counting, and is reported`() = runTest {
        val phone = anchored()
        assertThat(phone.rig.pump.squareBolusOnPump(1.0, 30)).isTrue()
        phone.read()
        val running = phone.aaps.validExtended.single()

        phone.aaps.registeredFrom = Long.MAX_VALUE
        delay(20_000L)
        assertThat(phone.rig.pump.suspendOnPump(true)).isTrue()
        phone.read()

        assertThat(phone.aaps.validBoluses).isEmpty()
        assertThat(phone.aaps.validExtended).containsExactly(running)
        assertThat(running.amount).isEqualTo(1.0)
        assertThat(phone.alerts.raised(HistoryProblem.ROW_NOT_TAKEN)).isEqualTo(1)
    }

    @Test
    fun `a process killed after the first-minute bolus was stored still ends the running record at the next read`() = runTest {
        val phone = anchored()
        assertThat(phone.rig.pump.squareBolusOnPump(1.0, 30)).isTrue()
        phone.read()

        delay(20_000L)
        assertThat(phone.rig.pump.suspendOnPump(true)).isTrue()
        phone.aaps.afterBolus = IllegalStateException("the process died after AAPS stored the bolus")
        assertThat(phone.read()).isInstanceOf(HistoryOutcome.NotRead::class.java)
        assertThat(phone.aaps.validExtended).hasSize(1)

        phone.restartProcess()
        phone.aaps.afterBolus = null
        phone.read()

        assertThat(phone.aaps.validBoluses.single().amount).isEqualTo(0.09)
        assertThat(phone.aaps.validExtended).isEmpty()
        assertThat(phone.alerts.posted).isEmpty()
    }

    @Test
    fun `a bolus row of a kind the import does not know is reported, not dropped silently`() = runTest {
        val phone = anchored()
        phone.bolus(1.0)
        val sequence = (phone.ledger.next(phone.serial) as ScanFrom.Cursor).sequence + 1
        phone.rewriteRow(sequence) { it.copy(type = 29) }

        phone.read()

        assertThat(phone.aaps.boluses).isEmpty()
        assertThat(phone.alerts.raised(HistoryProblem.ROW_NOT_TAKEN)).isEqualTo(1)
    }

    // The restart acknowledgement.

    @Test
    fun `a restart is acknowledged once status and history were read under its counter, also for a pump never read before`() = runTest {
        val phone = phone()
        phone.rig.pump.reboot()
        assertThat(phone.status()).isInstanceOf(app.aaps.pump.ypsopump.link.StatusRead.Read::class.java)
        assertThat(phone.restartSeen).isTrue()

        assertThat(phone.driver.readHistory(phone.serial, phone.sync)).isInstanceOf(HistoryOutcome.Read::class.java)

        assertThat(phone.restartSeen).isFalse()
        assertThat(phone.alerts.posted).isEmpty()
    }

    @Test
    fun `a history read that fails on a link that stayed up after a restart acknowledges it and says so`() = runTest {
        val phone = anchored()
        phone.rig.pump.reboot()
        phone.radio!!.answerWrite = { if (it == EVENT_INDEX) GattWrite.Status(YpsoWriteStatus.VALUE_INVALID.code) else null }

        assertThat(phone.read()).isInstanceOf(HistoryOutcome.NotRead::class.java)

        assertThat(phone.restartSeen).isFalse()
        assertThat(phone.alerts.raised(HistoryProblem.NOT_READ_AFTER_RESTART)).isEqualTo(1)
        phone.radio!!.answerWrite = { null }
        phone.read()
        assertThat(phone.alerts.cleared).isEqualTo(1)
    }

    @Test
    fun `a restart is not acknowledged when the link was lost`() = runTest {
        val phone = anchored()
        phone.rig.pump.reboot()
        phone.radio!!.stall = { characteristic, _ -> characteristic == EVENT_COUNT }

        assertThat(phone.read()).isInstanceOf(HistoryOutcome.NotRead::class.java)

        assertThat(phone.restartSeen).isTrue()
        phone.radio!!.stall = { _, _ -> false }
        phone.read()
        assertThat(phone.restartSeen).isFalse()
    }

    @Test
    fun `a restart is not acknowledged when the key was rejected`() = runTest {
        val phone = anchored()
        phone.rig.pump.reboot()
        assertThat(phone.status()).isInstanceOf(app.aaps.pump.ypsopump.link.StatusRead.Read::class.java)
        phone.rig.pump.expireKey()

        assertThat(phone.driver.readHistory(phone.serial, phone.sync)).isNotInstanceOf(HistoryOutcome.Read::class.java)

        assertThat(phone.restartSeen).isTrue()
        assertThat(phone.alerts.posted).isEmpty()
    }

    @Test
    fun `a restart during the history command is not acknowledged for either counter until both are read under the new one`() = runTest {
        val phone = anchored()
        phone.rig.pump.reboot()
        assertThat(phone.status()).isInstanceOf(app.aaps.pump.ypsopump.link.StatusRead.Read::class.java)
        val first = phone.store.session!!.rebootCounter
        var rebooted = false
        phone.radio!!.afterRead = { characteristic, _ ->
            if (characteristic == EVENT_COUNT && !rebooted) {
                rebooted = true
                phone.rig.pump.reboot()
            }
        }

        val outcome = phone.driver.readHistory(phone.serial, phone.sync)

        assertThat(rebooted).isTrue()
        assertThat(outcome).isNotInstanceOf(HistoryOutcome.Read::class.java)
        assertThat(phone.restartSeen).isTrue()
        phone.read()
        assertThat(phone.store.session!!.rebootCounter).isEqualTo(first + 1)
        assertThat(phone.restartSeen).isFalse()
    }

    @Test
    fun `a restart between the status read and the history command waits for a status read under the new counter`() = runTest {
        val phone = anchored()
        phone.rig.pump.reboot()
        assertThat(phone.status()).isInstanceOf(app.aaps.pump.ypsopump.link.StatusRead.Read::class.java)
        phone.rig.pump.reboot()

        assertThat(phone.driver.readHistory(phone.serial, phone.sync)).isInstanceOf(HistoryOutcome.Read::class.java)
        assertThat(phone.restartSeen).isTrue()

        phone.read()
        assertThat(phone.restartSeen).isFalse()
    }

    @Test
    fun `a restart is acknowledged once history is recorded, even when the import then fails`() = runTest {
        val phone = anchored()
        phone.bolus(1.0)
        phone.rig.pump.reboot()
        phone.aaps.throwing = IllegalStateException("AAPS could not store it")

        assertThat(phone.read()).isInstanceOf(HistoryOutcome.NotRead::class.java)

        assertThat(phone.restartSeen).isFalse()
    }

    @Test
    fun `a history command with no status read since the driver started acknowledges nothing`() = runTest {
        val phone = anchored()
        phone.rig.pump.reboot()
        assertThat(phone.status()).isInstanceOf(app.aaps.pump.ypsopump.link.StatusRead.Read::class.java)
        phone.driver.start(phone.rig.address)
        assertThat(phone.connect()).isTrue()

        assertThat(phone.driver.readHistory(phone.serial, phone.sync)).isInstanceOf(HistoryOutcome.Read::class.java)

        assertThat(phone.restartSeen).isTrue()
    }

    @Test
    fun `a resume point the ring has passed starts again from the cursor and brings everything in once`() = runTest {
        val phone = anchored(ScanLimits(maxRows = 10))
        repeat(8) {
            assertThat(phone.rig.pump.suspendOnPump(true)).isTrue()
            assertThat(phone.rig.pump.suspendOnPump(false)).isTrue()
        }
        phone.read()
        assertThat(phone.ledger.next(phone.serial)).isInstanceOf(ScanFrom.Resume::class.java)
        repeat(8) {
            assertThat(phone.rig.pump.suspendOnPump(true)).isTrue()
            assertThat(phone.rig.pump.suspendOnPump(false)).isTrue()
        }

        assertThat(phone.read()).isEqualTo(HistoryOutcome.NotRead(HistoryScan.ResumeLost("the earlier head was not found within the budget").toString()))
        assertThat(phone.ledger.next(phone.serial)).isInstanceOf(ScanFrom.Cursor::class.java)
        phone.readAll()

        assertThat(phone.aaps.basals).hasSize(16)
        assertThat(phone.aaps.created.map { it.second }).containsNoDuplicates()
        assertThat(phone.ledger.unhandled(phone.serial)).isEmpty()
    }

    @Test
    fun `a Stop and its Run split across commands of a backlog record each stop as long as it was, also with a cartridge change inside it`() = runTest {
        val phone = anchored(ScanLimits(maxRows = 3))
        repeat(4) { pair ->
            assertThat(phone.rig.pump.suspendOnPump(true)).isTrue()
            delay(5 * 60_000L)
            if (pair == 0) assertThat(phone.rig.pump.changeCartridge(150.0)).isTrue()
            delay(5 * 60_000L)
            assertThat(phone.rig.pump.suspendOnPump(false)).isTrue()
            delay(10 * 60_000L)
        }

        phone.readAll()

        assertThat(phone.aaps.basals).hasSize(4)
        phone.aaps.basals.values.forEach {
            assertThat(it.type).isEqualTo(PumpSync.TemporaryBasalType.PUMP_SUSPEND)
            assertNear("stop length", it.duration, 10 * 60_000L)
        }
    }

    // What the command does when the driver changes under it.

    @Test
    fun `a read on a stopped driver reads nothing and tells the user nothing, also when history is long unread`() = runTest {
        val phone = anchored()
        delay(31 * 60_000L)
        phone.driver.stop()

        assertThat(phone.driver.readHistory(phone.serial, phone.sync)).isInstanceOf(HistoryOutcome.NotRead::class.java)

        assertThat(phone.alerts.posted).isEmpty()
    }

    @Test
    fun `a stop of the driver during the scan records nothing and imports nothing`() = runTest {
        val phone = anchored()
        val before = phone.ledger.next(phone.serial)
        phone.bolus(1.0)
        assertThat(phone.status()).isInstanceOf(app.aaps.pump.ypsopump.link.StatusRead.Read::class.java)
        phone.radio!!.afterRead = { characteristic, _ -> if (characteristic == EVENT_VALUE) phone.driver.stop() }

        assertThat(phone.driver.readHistory(phone.serial, phone.sync)).isEqualTo(HistoryOutcome.Abandoned)

        assertThat(phone.ledger.next(phone.serial)).isEqualTo(before)
        assertThat(phone.ledger.unhandled(phone.serial)).isEmpty()
        assertThat(phone.aaps.calls).isEqualTo(0)
    }

    @Test
    fun `a pump forgotten during the import ends it at the next row`() = runTest {
        val phone = anchored()
        phone.bolus(1.0)
        phone.bolus(1.1)
        phone.aaps.beforeCall = { phone.driver.forgetPump() }

        assertThat(phone.read()).isEqualTo(HistoryOutcome.Abandoned)

        assertThat(phone.aaps.calls).isEqualTo(1)
        assertThat(phone.ledger.unhandled(phone.serial)).hasSize(2)
    }

    // How long a read goes on once its pump is forgotten: a removal waits that long before AAPS is told of a new pump.

    @Test
    fun `a read whose pump is forgotten during the scan ends at that instant`() = runTest {
        val phone = anchored()
        phone.bolus(1.0)
        assertThat(phone.status()).isInstanceOf(app.aaps.pump.ypsopump.link.StatusRead.Read::class.java)
        val first = phone.radio!!.readsOf(EVENT_VALUE) + 1
        var forgottenAt = -1L
        phone.radio!!.afterRead = { characteristic, ordinal ->
            if (characteristic == EVENT_VALUE && ordinal == first) {
                forgottenAt = currentTime
                phone.driver.forgetPump()
            }
        }

        assertThat(phone.driver.readHistory(phone.serial, phone.sync)).isEqualTo(HistoryOutcome.Abandoned)

        assertThat(currentTime - forgottenAt).isEqualTo(0L)
        assertThat(phone.aaps.calls).isEqualTo(0)
    }

    @Test
    fun `a read whose pump is forgotten while it waits for the ring to settle ends when the pause does`() = runTest {
        val phone = anchored()
        phone.bolus(1.0)
        assertThat(phone.status()).isInstanceOf(app.aaps.pump.ypsopump.link.StatusRead.Read::class.java)
        val first = phone.radio!!.readsOf(EVENT_VALUE) + 1
        var forgottenAt = -1L
        phone.radio!!.afterRead = { characteristic, ordinal ->
            if (characteristic == EVENT_VALUE && ordinal == first) phone.rig.pump.suspendOnPump(true)
            if (characteristic == EVENT_VALUE && ordinal == first + 1) launch {
                delay(1)
                forgottenAt = currentTime
                phone.driver.forgetPump()
            }
        }
        val began = currentTime

        assertThat(phone.driver.readHistory(phone.serial, phone.sync)).isEqualTo(HistoryOutcome.Abandoned)

        assertThat(forgottenAt).isGreaterThan(began)
        assertThat(currentTime - forgottenAt).isEqualTo(YpsoHistorySync.UNSETTLED_PAUSE_MILLIS - 1)
        assertThat(phone.aaps.calls).isEqualTo(0)
    }

    @Test
    fun `a key rejected during the import ends it at the next row`() = runTest {
        val phone = anchored()
        phone.bolus(1.0)
        phone.bolus(1.1)
        phone.aaps.beforeCall = {
            phone.rig.pump.expireKey()
            phone.driver.readStatus()
        }

        assertThat(phone.read()).isEqualTo(HistoryOutcome.Abandoned)

        assertThat(phone.aaps.calls).isEqualTo(1)
        assertThat(phone.ledger.unhandled(phone.serial)).hasSize(2)
    }

    @Test
    fun `a key rejected during the history read is told to the user as when a status read meets it`() = runTest {
        val phone = anchored()
        assertThat(phone.status()).isInstanceOf(app.aaps.pump.ypsopump.link.StatusRead.Read::class.java)
        phone.rig.pump.exchangeKey()

        assertThat(phone.driver.readHistory(phone.serial, phone.sync)).isNotInstanceOf(HistoryOutcome.Read::class.java)

        assertThat(phone.driver.problem.value).isEqualTo(app.aaps.pump.ypsopump.driver.YpsoProblem.KEY_REJECTED)
        assertThat(phone.driverAlerts.raised).containsExactly("key rejected")
    }

    private companion object {

        const val FILE = "ypso_history_import_test.db"
    }
}
