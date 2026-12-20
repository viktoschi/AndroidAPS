package app.aaps.pump.ypsopump.bolus

import app.aaps.core.data.model.BS
import app.aaps.core.interfaces.pump.emulator.EmulatorSpeed
import app.aaps.pump.ypsopump.history.FakeAaps
import app.aaps.pump.ypsopump.history.HistoryPhone
import app.aaps.pump.ypsopump.history.HistoryProblem
import app.aaps.pump.ypsopump.history.ScanLimits
import app.aaps.pump.ypsopump.history.YpsoHistoryImporter
import app.aaps.pump.ypsopump.history.pumpId
import app.aaps.pump.ypsopump.link.StatusRead
import app.aaps.pump.ypsopump.protocol.BolusState
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.BOLUS_STATUS
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.EVENT_VALUE
import app.aaps.pump.ypsopump.protocol.YpsoDecoding
import app.aaps.pump.ypsopump.protocol.YpsoHistory
import app.aaps.pump.ypsopump.protocol.YpsoStatus
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The boluses the driver records before sending them, against the emulated pump in virtual time. A bolus given on the
 * pump's menu stands for the one the driver's write would start: the pump writes the same row for both.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BolusRecordsTest {

    private val context = RuntimeEnvironment.getApplication()
    private val phones = mutableListOf<HistoryPhone>()

    @After
    fun tearDown() {
        phones.forEach { it.close() }
        context.deleteDatabase(FILE)
    }

    private suspend fun TestScope.anchored(limits: ScanLimits = ScanLimits()): HistoryPhone =
        HistoryPhone(this, context, FILE, limits).also { phones += it }.also {
            it.pair()
            it.read()
        }

    /** Recorded and, unless not [written], sent: the steps of the bolus command before it reads status, [after] ago. */
    private suspend fun HistoryPhone.sent(units: Double, written: Boolean = true, after: Long = 2_000): Long {
        val id = bolusRecords.sending(serial, Math.round(units * 100).toInt(), BS.Type.NORMAL, now(), ledger.newest(serial)!!)!!
        if (written) bolusRecords.written(serial, id, now())
        delay(after)
        return id
    }

    private fun HistoryPhone.record(temporaryId: Long): FakeAaps.Bolus = aaps.tempIdBoluses.getValue(temporaryId)

    private fun HistoryPhone.waiting(temporaryId: Long): Boolean = ledger.bolusAttempts.byId(serial, temporaryId) != null

    @Test
    fun `a row binds the attempt that carries its sequence, at the request while it runs and at what it gave once it ends`() = runTest {
        val phone = anchored()
        phone.rig.pump.speed = EmulatorSpeed.REAL
        val older = phone.sent(12.0)
        val id = phone.sent(12.0)
        // As the bolus command does: a status read on the same link names the bolus's row.
        phone.radio!!.rewrite = { characteristic, _, body ->
            if (characteristic == BOLUS_STATUS) (YpsoStatus.decodeBolusStatus(body) as YpsoDecoding.Ok).value.fast
                .takeIf { it.state != BolusState.IDLE }?.let { phone.bolusRecords.seen(phone.serial, id, it.sequence) }
            null
        }
        assertThat(phone.rig.pump.bolusOnPump(10.0)).isTrue()

        phone.read()
        val row = phone.ledger.newest(phone.serial)!!
        assertThat(phone.record(id).pumpId).isEqualTo(row.pumpId)
        assertThat(phone.record(id).amount).isEqualTo(12.0)
        assertThat(phone.record(older).pumpId).isNull()

        phone.awaitPump { !it.bolusRunning }
        phone.read()
        assertThat(phone.record(id).amount).isEqualTo(10.0)
        assertThat(phone.aaps.validBoluses.sumOf { it.amount }).isEqualTo(10.0)
        assertThat(phone.waiting(id)).isFalse()
    }

    @Test
    fun `without a sequence a row binds the oldest attempt that can hold it, and a row none can hold is its own bolus`() = runTest {
        val phone = anchored()
        phone.sent(0.5)
        val holds = phone.sent(2.0)
        phone.sent(2.0)
        val first = phone.bolus(1.0)
        phone.bolus(3.0)

        phone.read()

        assertThat(phone.record(holds).amount).isEqualTo(1.0)
        assertThat(phone.record(holds).timestamp - first).isIn(-1_000L..1_000L)
        val own = phone.aaps.validBoluses.single { it.temporaryId == null }
        assertThat(own.amount).isEqualTo(3.0)
        assertThat(phone.aaps.validBoluses.sumOf { it.amount }).isEqualTo(4.0)
    }

    @Test
    fun `a process that dies after AAPS took a row and before the row was marked binds the same attempt again`() = runTest {
        val phone = anchored()
        val first = phone.sent(2.0)
        val second = phone.sent(2.0)
        phone.bolus(2.0)
        phone.aaps.beforeCall = {
            phone.aaps.beforeCall = {}
            throw IllegalStateException("the read stops before the import")
        }
        phone.read()
        val row = phone.ledger.unhandled(phone.serial).single()
        YpsoHistoryImporter(phone.aaps, phone.aaps.persistence, phone.ledger, "").import(phone.serial, row, phone.now()) { null }
        phone.restartProcess()

        phone.read()

        assertThat(phone.record(first).amount).isEqualTo(2.0)
        assertThat(phone.record(second).amount).isEqualTo(0.0)
    }

    @Test
    fun `a row placed half a minute before an attempt was sent is not its row`() = runTest {
        val phone = anchored()
        phone.bolus(1.0)
        delay(30_000)
        val id = phone.sent(1.0)

        phone.read()

        assertThat(phone.record(id).amount).isEqualTo(0.0)
        assertThat(phone.aaps.validBoluses.single { it.temporaryId == null }.amount).isEqualTo(1.0)
    }

    @Test
    fun `a bolus recorded at the time of one that waits is not sent, and the one that waits keeps its row`() = runTest {
        val phone = anchored()
        val at = phone.now()
        val id = phone.bolusRecords.sending(phone.serial, 500, BS.Type.NORMAL, at, phone.ledger.newest(phone.serial)!!)!!
        phone.bolusRecords.written(phone.serial, id, at)
        phone.bolus(5.0)

        val second = phone.bolusRecords.sending(phone.serial, 100, BS.Type.NORMAL, at, phone.ledger.newest(phone.serial)!!)
        phone.read()

        assertThat(phone.record(id).amount).isEqualTo(5.0)
        assertThat(phone.aaps.validBoluses.sumOf { it.amount }).isEqualTo(5.0)
        assertThat(second).isNull()
    }

    @Test
    fun `an attempt with no row is set to 0 U by a whole read begun after its write, with no standard bolus delivering`() = runTest {
        val phone = anchored()
        val id = phone.sent(1.0)

        phone.read()

        assertThat(phone.record(id).amount).isEqualTo(0.0)
        assertThat(phone.record(id).timestamp).isEqualTo(id)
        assertThat(phone.waiting(id)).isFalse()
    }

    @Test
    fun `an attempt is not set to 0 U while a standard bolus delivers`() = runTest {
        val phone = anchored()
        phone.rig.pump.speed = EmulatorSpeed.REAL
        assertThat(phone.rig.pump.bolusOnPump(20.0)).isTrue()
        phone.read()
        val id = phone.sent(1.0)

        phone.read()
        assertThat(phone.rig.emulator.state().bolusRunning).isTrue()
        assertThat(phone.record(id).amount).isEqualTo(1.0)

        phone.awaitPump { !it.bolusRunning }
        phone.read()
        assertThat(phone.record(id).amount).isEqualTo(0.0)
    }

    @Test
    fun `an attempt is not set to 0 U by a read that began before its write`() = runTest {
        val phone = anchored()
        val id = phone.sent(1.0, written = false)
        phone.radio!!.afterRead = { characteristic, _ ->
            if (characteristic == BOLUS_STATUS && phone.ledger.bolusAttempts.byId(phone.serial, id)?.writtenAt == null) {
                delay(1_000)
                phone.bolusRecords.written(phone.serial, id, phone.now())
            }
        }

        phone.read()
        assertThat(phone.record(id).amount).isEqualTo(1.0)

        delay(2_000)
        phone.read()
        assertThat(phone.record(id).amount).isEqualTo(0.0)
    }

    @Test
    fun `an attempt is not set to 0 U by a read begun before a start the write made would show`() = runTest {
        val phone = anchored()
        val id = phone.sent(1.0, written = false, after = 0)
        assertThat(phone.status()).isInstanceOf(StatusRead.Read::class.java)
        phone.bolusRecords.written(phone.serial, id, phone.now())
        delay(BolusRecords.START_SHOWS_MILLIS - 1)

        phone.driver.readHistory(phone.serial, phone.sync)
        assertThat(phone.record(id).amount).isEqualTo(1.0)

        delay(1)
        phone.driver.readHistory(phone.serial, phone.sync)
        assertThat(phone.record(id).amount).isEqualTo(0.0)
    }

    @Test
    fun `an attempt is not set to 0 U by a read that did not reach the cursor`() = runTest {
        val phone = anchored(ScanLimits(maxRows = 2))
        val id = phone.sent(1.0)
        repeat(2) {
            assertThat(phone.rig.pump.suspendOnPump(true)).isTrue()
            assertThat(phone.rig.pump.suspendOnPump(false)).isTrue()
        }

        phone.read()
        assertThat(phone.record(id).amount).isEqualTo(1.0)

        phone.readAll()
        assertThat(phone.record(id).amount).isEqualTo(0.0)
    }

    @Test
    fun `an attempt a process left unmarked counts as written when the next one starts`() = runTest {
        val phone = anchored()
        val id = phone.sent(1.0, written = false)

        phone.read()
        assertThat(phone.record(id).amount).isEqualTo(1.0)

        phone.restartProcess()
        delay(2_000)
        phone.read()
        assertThat(phone.record(id).amount).isEqualTo(0.0)
    }

    @Test
    fun `an attempt stays counted once the ring is no longer the one its baseline was read in`() = runTest {
        val phone = anchored()
        val id = phone.sent(1.0)
        phone.bolus(1.0)
        val pump = phone.ledger.pumpState(phone.serial)!!
        phone.database.ledgerDao().pruneGenerationFrom(phone.serial, pump.generation, pump.cursor)

        repeat(3) { phone.read() }

        assertThat(phone.alerts.raised(HistoryProblem.GENERATION_CHANGED)).isEqualTo(1)
        assertThat(phone.record(id).amount).isEqualTo(1.0)
    }

    @Test
    fun `an attempt is not set to 0 U while a standard bolus row above it has no time`() = runTest {
        val phone = anchored()
        val id = phone.sent(1.0)
        phone.bolus(1.0)
        assertThat(phone.rig.pump.driftClock(-2 * 3_600_000L)).isTrue()

        phone.read()

        assertThat(phone.alerts.raised(HistoryProblem.ROW_WITHOUT_TIME)).isEqualTo(1)
        assertThat(phone.record(id).amount).isEqualTo(1.0)
    }

    @Test
    fun `an attempt is not set to 0 U while a bolus-aborted row is above it`() = runTest {
        val phone = anchored()
        val id = phone.sent(1.0)
        phone.bolus(1.0)
        phone.radio!!.rewrite = { characteristic, _, body ->
            if (characteristic != EVENT_VALUE) null
            else (YpsoHistory.decodeRow(body) as? YpsoDecoding.Ok)?.value?.takeIf { it.type == 2 }?.let { HistoryPhone.encode(it.copy(type = 29)) }
        }

        phone.read()

        assertThat(phone.alerts.raised(HistoryProblem.ROW_NOT_TAKEN)).isEqualTo(1)
        assertThat(phone.record(id).amount).isEqualTo(1.0)
    }

    @Test
    fun `an attempt a status read saw delivering is not set to 0 U when no row binds it`() = runTest {
        val phone = anchored()
        phone.rig.pump.speed = EmulatorSpeed.REAL
        val id = phone.sent(12.0)
        // The bolus's row comes in a type the import does not know.
        phone.radio!!.rewrite = { characteristic, _, body ->
            when (characteristic) {
                BOLUS_STATUS -> {
                    (YpsoStatus.decodeBolusStatus(body) as YpsoDecoding.Ok).value.fast
                        .takeIf { it.state != BolusState.IDLE }?.let { phone.bolusRecords.seen(phone.serial, id, it.sequence) }
                    null
                }

                EVENT_VALUE  -> (YpsoHistory.decodeRow(body) as? YpsoDecoding.Ok)?.value?.takeIf { it.type == 2 || it.type == 19 }?.let { HistoryPhone.encode(it.copy(type = 99)) }
                else         -> null
            }
        }
        assertThat(phone.rig.pump.bolusOnPump(10.0)).isTrue()
        phone.read()

        phone.awaitPump { !it.bolusRunning }
        phone.read()

        assertThat(phone.record(id).amount).isEqualTo(12.0)
        assertThat(phone.ledger.bolusAttempts.byId(phone.serial, id)?.sequence).isNotNull()
    }

    @Test
    fun `a record the user removed stays removed when its row binds it, and raises no alert`() = runTest {
        val phone = anchored()
        val id = phone.sent(1.0)
        phone.record(id).valid = false
        phone.bolus(0.8)

        phone.read()

        assertThat(phone.record(id).amount).isEqualTo(0.8)
        assertThat(phone.record(id).pumpId).isNotNull()
        assertThat(phone.aaps.validBoluses).isEmpty()
        assertThat(phone.alerts.posted).isEmpty()
    }

    @Test
    fun `an attempt whose row AAPS does not take stays counted`() = runTest {
        val phone = anchored()
        phone.bolus(1.0)
        val id = phone.sent(1.0)
        phone.aaps.registeredFrom = id

        phone.read()

        assertThat(phone.alerts.raised(HistoryProblem.ROW_NOT_TAKEN)).isEqualTo(1)
        assertThat(phone.record(id).amount).isEqualTo(1.0)
    }

    @Test
    fun `an attempt whose running row AAPS did not take is bound by the row once it ends`() = runTest {
        val phone = anchored()
        phone.rig.pump.speed = EmulatorSpeed.REAL
        val id = phone.sent(2.0)
        assertThat(phone.rig.pump.bolusOnPump(2.0)).isTrue()
        val registeredFrom = phone.aaps.registeredFrom
        phone.aaps.registeredFrom = Long.MAX_VALUE
        phone.read()
        phone.aaps.registeredFrom = registeredFrom

        phone.awaitPump { !it.bolusRunning }
        phone.read()

        assertThat(phone.aaps.validBoluses.map { it.amount }).containsExactly(2.0)
        assertThat(phone.record(id).pumpId).isNotNull()
    }

    @Test
    fun `a row whose attempt has no record in AAPS is its own bolus`() = runTest {
        val phone = anchored()
        val id = phone.now()
        phone.ledger.bolusAttempts.sending(phone.serial, id, 100, phone.ledger.newest(phone.serial)!!)
        phone.bolusRecords.written(phone.serial, id, id)
        phone.bolus(1.0)

        phone.read()

        assertThat(phone.aaps.validBoluses.map { it.amount }).containsExactly(1.0)
    }

    private companion object {

        const val FILE = "bolus-records-test.db"
    }
}
