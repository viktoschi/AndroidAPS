package app.aaps.pump.ypsopump

import app.aaps.pump.ypsopump.driver.ClockSyncOutcome
import app.aaps.pump.ypsopump.driver.ClockSyncRefusal
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.SYSTEM_DATE
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.SYSTEM_TIME
import app.aaps.pump.ypsopump.protocol.YpsoClock
import app.aaps.pump.ypsopump.protocol.YpsoEncoding
import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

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
    fun `a clock read across midnight reads the date again`() {
        rig.ready()
        rig.phone = LocalDateTime.of(2026, 12, 16, 0, 0, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val datesBefore = rig.radio.readsOf(SYSTEM_DATE)
        val timeReadsBefore = rig.radio.readsOf(SYSTEM_TIME)
        val timeWritesBefore = rig.radio.writesOf(SYSTEM_TIME)
        rig.radio.rewrite = { characteristic, ordinal, body ->
            if (characteristic == SYSTEM_DATE && ordinal == datesBefore + 1) {
                (YpsoClock.encodeDate(LocalDate.of(2026, 12, 15)) as YpsoEncoding.Ok).value
            } else null
        }

        assertThat(sync()).isEqualTo(ClockSyncOutcome.AlreadyRight)
        assertThat(rig.radio.readsOf(SYSTEM_DATE)).isEqualTo(datesBefore + 2)
        assertThat(rig.radio.readsOf(SYSTEM_TIME)).isEqualTo(timeReadsBefore + 1)
        assertThat(rig.radio.writesOf(SYSTEM_TIME)).isEqualTo(timeWritesBefore)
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
