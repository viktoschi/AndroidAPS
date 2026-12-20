package app.aaps.pump.ypsopump

import app.aaps.pump.ypsopump.driver.ClockSyncOutcome
import app.aaps.pump.ypsopump.driver.ClockSyncRefusal
import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class YpsoClockSyncPluginTest {

    private val context = RuntimeEnvironment.getApplication()
    private val rig = TempBasalRig(context, List(24) { 80 }, FILE)

    @After
    fun tearDown() = rig.close()

    private fun sync(): ClockSyncOutcome {
        val command = YpsoSyncClock("test")
        rig.command { executeCustomCommand(command) }
        return command.outcome!!
    }

    @Test
    fun `a pump clock off by hours is set to the phone clock, and then reads right`() {
        rig.ready()
        assertThat(rig.pump.driftClock(-2 * 3_600_000L)).isTrue()

        val first = sync()

        assertThat(first).isInstanceOf(ClockSyncOutcome.Synced::class.java)
        assertThat(sync()).isEqualTo(ClockSyncOutcome.AlreadyRight)
    }

    @Test
    fun `a pump clock already right is left alone`() {
        rig.ready()

        assertThat(sync()).isEqualTo(ClockSyncOutcome.AlreadyRight)
    }

    @Test
    fun `a running standard bolus keeps the pump clock from being set`() {
        rig.ready()
        assertThat(rig.pump.driftClock(-3_600_000L)).isTrue()
        assertThat(rig.pump.bolusOnPump(2.0)).isTrue()

        assertThat(sync()).isEqualTo(ClockSyncOutcome.Refused(ClockSyncRefusal.DeliveryRunning))
    }

    @Test
    fun `a running temporary basal keeps the pump clock from being set`() {
        rig.ready()
        assertThat(rig.pump.driftClock(-3_600_000L)).isTrue()
        assertThat(rig.pump.tempBasalOnPump(150, 30)).isTrue()

        assertThat(sync()).isEqualTo(ClockSyncOutcome.Refused(ClockSyncRefusal.DeliveryRunning))
    }

    private companion object {

        const val FILE = "ypso_clock_sync_plugin_test.db"
    }
}
