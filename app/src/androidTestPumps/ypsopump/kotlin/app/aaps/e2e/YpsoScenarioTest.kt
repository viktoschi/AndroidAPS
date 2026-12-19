package app.aaps.e2e

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.aaps.core.interfaces.notifications.NotificationId
import app.aaps.core.interfaces.rx.events.EventProfileChangeRequested
import app.aaps.di.testGraphs
import app.aaps.e2e.scenario.AbstractPumpScenarioTest
import app.aaps.e2e.scenario.PumpScenario
import app.aaps.e2e.scenario.PumpUnderTest
import app.aaps.pump.ypsopump.R
import app.aaps.pump.ypsopump.di.YpsoAccessors
import com.google.common.truth.Truth.assertWithMessage
import kotlinx.coroutines.runBlocking
import org.junit.Ignore
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The YpsoPump driver against its emulator, through the real command queue. See [AbstractPumpScenarioTest]. The tests
 * here are for what only the YpsoPump does.
 */
@RunWith(AndroidJUnit4::class)
class YpsoScenarioTest : AbstractPumpScenarioTest() {

    override fun pumpUnderTest(): PumpUnderTest = YpsoPumpUnderTest()

    @Ignore("How a real YpsoPump ends a bolus it stops by itself, as at an occlusion, was never seen")
    @Test
    override fun aBolusThePumpStopsCountsWhatItGave() {
    }

    /**
     * The pump takes no basal profile: AAPS sets a profile switch only once the user has programmed its rates on the
     * pump. Until then the switch is refused with the driver's reason, and AAPS keeps the profile it ran.
     */
    @Test
    fun aProfileSwitchIsSetOnceThePumpIsProgrammedWithIt() {
        scenario.bringUp()
        scenario.pair()

        assertWithMessage("the switch is set while the pump holds the old rates").that(scenario.profileWrittenOnce(SWITCHED_PERCENT)).isFalse()
        assertWithMessage("AAPS runs the profile at").that(runningPercentage()).isEqualTo(PAIRED_PERCENT)
        val program = checkNotNull(plugin.driver.basal.schedule?.schedule?.program) { "The driver holds no schedule" }
        val hours = (0 until HOURS_PER_DAY).joinToString(", ") { "%02d:00".format(it) }
        val reason = InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.ypsopump_basal_differs, program.name, hours)
        assertWithMessage("the reason AAPS shows").that(shown(NotificationId.FAILED_UPDATE_PROFILE)).isEqualTo(reason)

        val rate = PumpScenario.BASAL_RATE * SWITCHED_PERCENT / PERCENT
        assertWithMessage("the user programs the pump").that(scenario.control.programBasalOnPump(List(HOURS_PER_DAY) { rate })).isTrue()
        testGraphs.rxBus.send(EventProfileChangeRequested())
        scenario.awaitTrue("AAPS runs the switch at $SWITCHED_PERCENT %", PROFILE_TIMEOUT) { runningPercentage() == SWITCHED_PERCENT }
        scenario.awaitQueueIdle()
        assertWithMessage("the reason is still shown").that(shown(NotificationId.FAILED_UPDATE_PROFILE)).isNull()
        scenario.checkStatusShown()
    }

    private val plugin get() = (testGraphs.rootGraph as YpsoAccessors).ypsoPumpPlugin

    private fun runningPercentage(): Int? =
        runBlocking { testGraphs.persistenceLayer.getEffectiveProfileSwitchActiveAt(testGraphs.dateUtil.now()) }?.originalPercentage

    private fun shown(id: NotificationId): String? = testGraphs.notificationManager.notifications.value.firstOrNull { it.id == id }?.text

    private companion object {

        const val PAIRED_PERCENT = 100

        /** 0.6 U/h, a rate the pump's menu holds. */
        const val SWITCHED_PERCENT = 120
        const val PERCENT = 100.0
        const val HOURS_PER_DAY = 24

        /** A status read and a schedule read, with room. */
        const val PROFILE_TIMEOUT = 120_000L
    }
}
