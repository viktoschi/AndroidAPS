package app.aaps.pump.ypsopump

import app.aaps.core.data.pump.defs.PumpType
import app.aaps.core.interfaces.pump.PumpEnactResult
import app.aaps.core.interfaces.pump.PumpRate
import app.aaps.core.interfaces.pump.emulator.EmulatedCommand
import app.aaps.core.interfaces.pump.emulator.EmulatedExtendedBolus
import app.aaps.pump.ypsopump.history.FakeAaps
import app.aaps.pump.ypsopump.history.pumpId
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.BOLUS_START_STOP
import app.aaps.pump.ypsopump.protocol.ble.GattWrite
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The start of an extended bolus through the plugin on the emulator, with the phone's and the pump's time virtual. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class YpsoExtendedStartPluginTest {

    private val context = RuntimeEnvironment.getApplication()
    private val rig = TempBasalRig(context, List(24) { 80 }, FILE)
    private val pump get() = rig.pump

    @After
    fun tearDown() = rig.close()

    /** Ready, and later than every row the ledger has seen so far. */
    private fun ready() {
        rig.ready()
        rig.seconds(10)
    }

    private fun start(units: Double = 1.0, minutes: Int = 30): PumpEnactResult = rig.command { setExtendedBolus(units, minutes) }

    private fun running(): EmulatedExtendedBolus? = pump.state(linkUp = true).extendedBolus

    private fun held(): FakeAaps.Extended? = rig.aaps.extendedAt(rig.phone)

    private fun rowId(): Long = rig.ledger.newestOfTypes(rig.serial, listOf(1, 3, 17, 18))!!.key.pumpId

    private fun bolusWrites(): Int = rig.radio.writesOf(BOLUS_START_STOP)

    private fun PumpEnactResult.saysThat(text: Int) = assertWithMessage(comment).that(comment).startsWith("$text")

    /** Stop, a new cartridge of [units], and Run on the menu. */
    private fun cartridge(units: Double) {
        assertThat(pump.suspendOnPump(true)).isTrue()
        assertThat(pump.changeCartridge(units)).isTrue()
        assertThat(pump.suspendOnPump(false)).isTrue()
    }

    @Test
    fun `an extended bolus reaches the pump as asked, AAPS counts it from before the write, and after the queued read holds the row's record only`() {
        ready()
        var heldAtWrite: FakeAaps.Extended? = null
        rig.radio.answerWrite = {
            if (it == BOLUS_START_STOP) heldAtWrite = held()
            null
        }
        val sentFrom = rig.phone

        val result = start(1.0, 30)

        assertWithMessage(result.comment).that(result.success).isTrue()
        assertThat(result.enacted).isTrue()
        assertThat(running()).isEqualTo(EmulatedExtendedBolus(1.0, 30))
        assertThat(heldAtWrite!!.amount).isEqualTo(1.0)
        assertThat(heldAtWrite!!.duration).isEqualTo(30 * 60_000L)
        assertThat(heldAtWrite!!.timestamp).isAtLeast(sentFrom)
        assertThat(rig.queuedNames()).contains("YpsoReadHistory")
        rig.runQueue()
        val row = rig.aaps.extended.getValue(rowId())
        assertThat(rig.aaps.validExtended).containsExactly(row)
        assertThat(row.amount).isEqualTo(1.0)
        assertThat(row.duration).isEqualTo(30 * 60_000L)
        assertThat(bolusWrites()).isEqualTo(1)
    }

    /** Each case leaves the pump as the next one needs it; none sends or stores anything. */
    @Test
    fun `each refusal sends nothing, stores nothing and names the refusal`() {
        fun refused(text: Int, units: Double = 1.0, minutes: Int = 30, attempt: () -> PumpEnactResult = { start(units, minutes) }) {
            val records = rig.aaps.extended.mapValues { it.value.valid }
            val writes = bolusWrites()
            val result = attempt()
            assertWithMessage(result.comment).that(result.success).isFalse()
            result.saysThat(text)
            assertWithMessage(result.comment).that(bolusWrites()).isEqualTo(writes)
            assertWithMessage(result.comment).that(rig.aaps.extended.mapValues { it.value.valid }).isEqualTo(records)
        }

        refused(R.string.ypsopump_tbr_no_pump) { runBlocking { rig.plugin.setExtendedBolus(1.0, 30) } }
        ready()
        refused(R.string.ypsopump_extended_out_of_range, minutes = 20)
        refused(R.string.ypsopump_extended_out_of_range, units = 30.1)
        refused(R.string.ypsopump_extended_out_of_range, minutes = 735)
        assertThat(pump.squareBolusOnPump(1.0, 30)).isTrue()
        refused(R.string.ypsopump_extended_running)
        assertThat(pump.suspendOnPump(true)).isTrue()
        refused(R.string.ypsopump_tbr_pump_stopped)
        assertThat(pump.changeCartridge(0.0)).isTrue()
        assertThat(pump.suspendOnPump(false)).isTrue()
        refused(R.string.ypsopump_tbr_no_insulin)
        cartridge(0.9)
        refused(R.string.ypsopump_bolus_above_level)
        cartridge(100.0)
        runBlocking { rig.aaps.syncExtendedBolusWithPumpId(rig.phone - 60_000L, PumpRate(1.0), 30 * 60_000L, false, 1L, PumpType.YPSOPUMP, rig.serial) }
        refused(R.string.ypsopump_extended_counted)
        rig.aaps.extended.getValue(1L).valid = false
        rig.emulator.reboot()
        rig.command { getPumpStatus("test") }
        rig.clearQueue()
        refused(R.string.ypsopump_tbr_restart)
    }

    @Test
    fun `a write the pump refuses, or one that never left, leaves nothing counted`() {
        ready()
        rig.radio.answerWrite = { if (it == BOLUS_START_STOP) GattWrite.Status(135) else null }

        val refused = start()

        assertThat(refused.success).isFalse()
        refused.saysThat(R.string.ypsopump_extended_not_started)
        assertThat(bolusWrites()).isEqualTo(1)
        assertThat(running()).isNull()
        assertThat(held()).isNull()
        assertThat(rig.aaps.validExtended).isEmpty()

        rig.radio.answerWrite = { null }
        rig.seconds(10)
        rig.aaps.beforeCall = {
            rig.aaps.beforeCall = {}
            rig.emulator.breakLink()
        }

        val notSent = start()

        assertThat(notSent.success).isFalse()
        notSent.saysThat(R.string.ypsopump_extended_not_started)
        assertThat(bolusWrites()).isEqualTo(1)
        assertThat(running()).isNull()
        assertThat(held()).isNull()
        assertThat(rig.aaps.validExtended).isEmpty()
    }

    @Test
    fun `a start whose answer is lost fails, AAPS counts the request at once, and the queued reads leave the row's record only`() {
        ready()
        assertThat(rig.emulator.loseAnswer(EmulatedCommand.EXTENDED_BOLUS_START)).isTrue()

        val result = start()

        assertThat(result.success).isFalse()
        result.saysThat(R.string.ypsopump_extended_start_unknown)
        assertThat(running()).isNotNull()
        assertThat(held()!!.amount).isEqualTo(1.0)
        assertThat(rig.queuedNames()).containsExactly("Status")
        rig.runQueue()
        val row = rig.aaps.extended.getValue(rowId())
        assertThat(rig.aaps.validExtended).containsExactly(row)
        assertThat(held()).isSameInstanceAs(row)
        assertThat(bolusWrites()).isEqualTo(1)
    }

    @Test
    fun `a start whose command is lost fails and is counted, a second start is refused, and the queued reads leave nothing counted`() {
        ready()
        assertThat(rig.emulator.loseCommand(EmulatedCommand.EXTENDED_BOLUS_START)).isTrue()

        val result = start()

        assertThat(result.success).isFalse()
        assertThat(running()).isNull()
        assertThat(held()!!.amount).isEqualTo(1.0)
        val again = start()
        again.saysThat(R.string.ypsopump_extended_counted)
        assertThat(bolusWrites()).isEqualTo(1)
        rig.runQueue()
        assertThat(held()).isNull()
        assertThat(rig.aaps.validExtended).isEmpty()
        assertThat(running()).isNull()
    }

    @Test
    fun `a standard bolus given on the pump while the extended bolus runs gives both records`() {
        ready()
        assertWithMessage("started").that(start().success).isTrue()
        rig.runQueue()
        rig.minutes(2)
        assertThat(pump.bolusOnPump(2.0)).isTrue()
        rig.minutes(1)

        rig.status()

        assertThat(rig.aaps.validBoluses.map { it.amount }).containsExactly(2.0)
        val row = rig.aaps.extended.getValue(rowId())
        assertThat(rig.aaps.validExtended).containsExactly(row)
        assertThat(row.amount).isEqualTo(1.0)
        assertThat(running()).isNotNull()
    }

    @Test
    fun `a write that throws returns no sooner than a start would show, keeps the record and queues a status read`() {
        ready()
        var thrownAt: Long? = null
        rig.radio.answerWrite = {
            if (it == BOLUS_START_STOP) {
                thrownAt = rig.phone
                throw IllegalStateException("the radio failed")
            }
            null
        }

        val result = start()

        assertThat(thrownAt).isNotNull()
        assertThat(rig.phone - thrownAt!!).isAtLeast(START_SHOWS_MILLIS)
        assertThat(result.success).isFalse()
        result.saysThat(R.string.ypsopump_extended_start_unknown)
        assertThat(held()!!.amount).isEqualTo(1.0)
        assertThat(rig.queuedNames()).containsExactly("Status")
    }

    private companion object {

        const val FILE = "ypso_extended_start_plugin_test.db"

        /** The time the pump takes at most to show a bolus it started, the protocol document says. */
        const val START_SHOWS_MILLIS = 1_500L
    }
}
