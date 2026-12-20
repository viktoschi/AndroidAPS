package app.aaps.pump.ypsopump

import app.aaps.core.data.plugin.PluginType
import app.aaps.core.interfaces.pump.PumpEnactResult
import app.aaps.core.interfaces.pump.emulator.EmulatedCommand
import app.aaps.core.interfaces.pump.emulator.EmulatedExtendedBolus
import app.aaps.pump.ypsopump.history.FakeAaps
import app.aaps.pump.ypsopump.history.pumpId
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.BOLUS_START_STOP
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.BOLUS_STATUS
import app.aaps.pump.ypsopump.protocol.YpsoChecksum
import app.aaps.pump.ypsopump.protocol.ble.GattWrite
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The cancel of an extended bolus through the plugin on the emulator, with the phone's and the pump's time virtual. The
 * square boluses are started on the pump's menu: the cancel stops whatever runs.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class YpsoExtendedBolusPluginTest {

    private val context = RuntimeEnvironment.getApplication()
    private val rig = TempBasalRig(context, List(24) { 80 }, FILE)
    private val pump get() = rig.pump

    @After
    fun tearDown() = rig.close()

    private fun cancel(): PumpEnactResult = rig.command { cancelExtendedBolus() }

    private fun running(): EmulatedExtendedBolus? = pump.state(linkUp = true).extendedBolus

    private fun held(): FakeAaps.Extended? = rig.aaps.extendedAt(rig.phone)

    private fun PumpEnactResult.saysThat(text: Int) = assertWithMessage(comment).that(comment).startsWith("$text")

    /** The record of the newest square or combination bolus row, which is the one the pump gave last. */
    private fun rowId(): Long = rig.ledger.newestOfTypes(rig.serial, listOf(1, 3, 17, 18))!!.key.pumpId

    /** A square bolus of [units] over [minutes] started on the pump, and the status and history read that bring it into AAPS. */
    private fun squareOnPump(units: Double, minutes: Int) {
        assertThat(pump.squareBolusOnPump(units, minutes)).isTrue()
        rig.status()
        assertThat(held()!!.amount).isEqualTo(units)
    }

    /**
     * Ten and a half minutes into a 1.0 U square bolus over 30 min the emulated pump has given its first 9 % at once and
     * three of ten equal steps of the rest: 0.36 U, which AAPS counts over the ten whole minutes from the bolus's start.
     */
    @Test
    fun `a square bolus started on the pump and cancelled from AAPS stops, and AAPS holds what it gave and nothing running, with success`() {
        rig.ready()
        val at = rig.phone
        squareOnPump(1.0, 30)
        rig.minutes(10)
        rig.seconds(30)

        val result = cancel()

        assertWithMessage(result.comment).that(result.success).isTrue()
        assertThat(result.enacted).isTrue()
        result.saysThat(R.string.ypsopump_extended_stopped)
        assertThat(running()).isNull()
        assertThat(held()).isNull()
        val record = rig.aaps.extended.getValue(rowId())
        assertThat(record.amount).isWithin(1e-9).of(0.36)
        assertThat(record.duration).isEqualTo(10 * 60_000L)
        assertThat(record.timestamp - at).isIn(-1_000L..1_000L)
        assertThat(rig.aaps.validExtended).containsExactly(record)
        assertThat(rig.queuedNames()).doesNotContain("Status")
    }

    @Test
    fun `a square bolus cancelled from AAPS in its first minute leaves a bolus of what the pump gave and nothing running`() {
        rig.ready()
        squareOnPump(1.0, 30)
        rig.seconds(20)

        val result = cancel()

        assertWithMessage(result.comment).that(result.success).isTrue()
        assertThat(running()).isNull()
        assertThat(held()).isNull()
        assertThat(rig.aaps.validExtended).isEmpty()
        assertThat(rig.aaps.validBoluses.map { it.amount }).containsExactly(0.09)
    }

    @Test
    fun `a slow block that reads state 2 counts as running, and the cancel is sent`() {
        rig.ready()
        squareOnPump(1.0, 30)
        rig.minutes(5)
        rig.seconds(30)
        val readsBefore = rig.radio.readsOf(BOLUS_STATUS)
        rig.radio.rewrite = { c, n, body -> if (c == BOLUS_STATUS && n == readsBefore + 1) YpsoChecksum.append(body.copyOf(body.size - YpsoChecksum.SIZE).also { it[SLOW_STATE] = 2 }) else null }

        val result = cancel()

        assertWithMessage(result.comment).that(result.success).isTrue()
        assertThat(rig.bolusWrites()).isEqualTo(1)
        assertThat(running()).isNull()
        assertThat(held()).isNull()
    }

    @Test
    fun `with nothing running the cancel sends nothing, and the history read ends what AAPS still held, with success`() {
        rig.ready()
        squareOnPump(1.0, 30)
        rig.minutes(5)
        rig.seconds(30)
        assertThat(pump.suspendOnPump(true)).isTrue()
        assertThat(pump.suspendOnPump(false)).isTrue()
        assertThat(held()).isNotNull()

        val result = cancel()

        assertWithMessage(result.comment).that(result.success).isTrue()
        assertThat(result.enacted).isFalse()
        result.saysThat(R.string.ypsopump_extended_nothing_running)
        assertThat(rig.bolusWrites()).isEqualTo(0)
        assertThat(held()).isNull()
        assertThat(rig.aaps.extended.getValue(rowId()).duration).isEqualTo(5 * 60_000L)
    }

    /**
     * After a restart the pump is in Stop and knows no level: the user fills it, runs it and starts a square bolus on it.
     * A status read sees the restart, and AAPS is restarted before history is read: the new driver has read no status.
     */
    @Test
    fun `with a pump restart not acknowledged when AAPS restarted, the cancel reads status and history first and then goes out`() {
        rig.ready()
        rig.emulator.reboot()
        assertThat(pump.changeCartridge(100.0)).isTrue()
        assertThat(pump.suspendOnPump(false)).isTrue()
        assertThat(pump.squareBolusOnPump(1.0, 30)).isTrue()
        rig.command { getPumpStatus("test") }
        rig.clearQueue()
        assertThat(rig.plugin.driver.restartSeen).isTrue()
        rig.plugin.setPluginEnabledBlocking(PluginType.PUMP, false)
        rig.plugin.setPluginEnabledBlocking(PluginType.PUMP, true)
        rig.minutes(5)
        rig.seconds(30)

        val result = cancel()

        assertWithMessage(result.comment).that(result.success).isTrue()
        assertThat(rig.plugin.driver.restartSeen).isFalse()
        assertThat(running()).isNull()
        assertThat(held()).isNull()
        assertThat(rig.aaps.extended.getValue(rowId()).duration).isEqualTo(5 * 60_000L)
    }

    @Test
    fun `a cancel whose answer is lost fails and keeps the programmed record, and the queued reads leave what the pump gave`() {
        rig.ready()
        squareOnPump(1.0, 30)
        rig.minutes(10)
        rig.seconds(30)
        assertThat(rig.emulator.loseAnswer(EmulatedCommand.EXTENDED_BOLUS_STOP)).isTrue()

        val result = cancel()

        assertThat(result.success).isFalse()
        result.saysThat(R.string.ypsopump_extended_stop_unknown)
        assertThat(running()).isNull()
        assertThat(held()!!.amount).isEqualTo(1.0)
        assertThat(rig.queuedNames()).containsExactly("Status")
        rig.seconds(5)
        rig.runQueue()
        assertThat(held()).isNull()
        assertThat(rig.aaps.extended.getValue(rowId()).amount).isWithin(1e-9).of(0.36)
        assertThat(rig.bolusWrites()).isEqualTo(1)
    }

    @Test
    fun `a cancel the pump refuses fails, and the queued history read keeps what runs`() {
        rig.ready()
        squareOnPump(1.0, 30)
        rig.minutes(5)
        rig.seconds(30)
        rig.radio.answerWrite = { if (it == BOLUS_START_STOP) GattWrite.Status(135) else null }

        val result = cancel()

        assertThat(result.success).isFalse()
        result.saysThat(R.string.ypsopump_extended_not_stopped)
        assertThat(running()).isNotNull()
        assertThat(rig.queuedNames()).containsExactly("YpsoReadHistory")
        rig.runQueue()
        assertThat(held()!!.amount).isEqualTo(1.0)
    }

    private fun TempBasalRig.bolusWrites(): Int = radio.writesOf(BOLUS_START_STOP)

    private companion object {

        const val FILE = "ypso_extended_bolus_plugin_test.db"

        /** The state byte of the slow block in the bolus status. */
        const val SLOW_STATE = 13
    }
}
