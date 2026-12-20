package app.aaps.pump.ypsopump

import app.aaps.core.interfaces.notifications.NotificationId
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.TEMP_BASAL_START_STOP
import com.google.common.truth.Expect
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mockingDetails
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The phone's clock set back an hour and then right again, while the pump's clock is right and time goes on: the pump's
 * program A gives 1.00 U/h at 06:00, its hour throughout, and 0.50 U/h at 05:00, the phone's hour while it is set back.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class YpsoPhoneClockPluginTest {

    @get:Rule val expect: Expect = Expect.create()

    private val rig = TempBasalRig(RuntimeEnvironment.getApplication(), RATES, FILE)

    @After
    fun tearDown() = rig.close()

    private fun clockPosts(): List<Any?> = mockingDetails(rig.notificationManager).invocations
        .filter { it.method.name == "post" && it.arguments[0] == NotificationId.PUMP_WARNING }.map { it.arguments[1] }

    private fun clockDismissals(): Int = mockingDetails(rig.notificationManager).invocations
        .count { it.method.name == "dismiss" && it.arguments[0] == NotificationId.PUMP_WARNING }

    @Test
    fun `the phone's clock set back an hour leaves the pump's hour, its rate and the percent sent as the pump's clock gives them`() {
        rig.ready()
        rig.minutes(30)
        rig.status()
        expect.that(rig.pumpHour()).isEqualTo(6)
        expect.that(rig.plugin.baseBasalRate.cU).isEqualTo(1.0)
        expect.that(clockPosts()).isEmpty()

        rig.phoneClockSetBy = -HOUR_MILLIS
        rig.minutes(1)
        expect.withMessage("before a read").that(rig.plugin.baseBasalRate.cU).isEqualTo(1.0)
        rig.status()
        expect.withMessage("after a status and a history read").that(rig.plugin.baseBasalRate.cU).isEqualTo(1.0)
        expect.that(clockPosts()).containsExactly("${R.string.ypsopump_clock_ahead} 60")

        val reduced = rig.absolute(0.5, 30)
        expect.withMessage(reduced.comment).that(reduced.success).isTrue()
        expect.withMessage("0.50 U/h at 1.00 U/h").that(rig.pump.state(linkUp = false).tempBasal?.percent).isEqualTo(50)
        rig.runQueue()

        val writes = rig.radio.writesOf(TEMP_BASAL_START_STOP)
        val increase = rig.absolute(2.0, 30)
        expect.withMessage(increase.comment).that(increase.success).isFalse()
        expect.that(increase.comment).startsWith("${R.string.ypsopump_tbr_clock_off}")
        expect.withMessage("temporary basal writes").that(rig.radio.writesOf(TEMP_BASAL_START_STOP)).isEqualTo(writes)
        rig.runQueue()

        val dismissed = clockDismissals()
        rig.phoneClockSetBy = 0
        rig.minutes(1)
        rig.status()
        expect.that(clockDismissals()).isEqualTo(dismissed + 1)
        expect.that(clockPosts()).hasSize(1)
        expect.that(rig.pumpHour()).isEqualTo(6)
        expect.that(rig.plugin.baseBasalRate.cU).isEqualTo(1.0)
    }

    private companion object {

        const val FILE = "ypso_phone_clock_plugin_test.db"
        const val HOUR_MILLIS = 3_600_000L
        val RATES = List(24) { hour -> if (hour == 6) 100 else if (hour == 5) 50 else 80 }
    }
}
