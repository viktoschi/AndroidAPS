package app.aaps.pump.ypsopump

import app.aaps.core.data.plugin.PluginType
import app.aaps.core.interfaces.pump.PumpEnactResult
import app.aaps.core.interfaces.pump.emulator.EmulatedCommand
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The situations of issue 16's seven shared scenarios (`AbstractPumpScenarioTest`), through the plugin and the queue's
 * commands on the emulator, until the scenario adapter for this pump runs them. The test profile is one block of
 * 0.5 U/h, as the scenarios' is, so their rates are the same percents here. After each step the queued commands run, as
 * the scenarios wait for an idle queue, and AAPS and the pump must agree as `PumpScenario.checkTempBasal` asks.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class YpsoTempBasalScenarioTest {

    private val rig = TempBasalRig(RuntimeEnvironment.getApplication(), List(24) { BASE }, FILE)

    @After
    fun tearDown() = rig.close()

    private fun step(run: () -> PumpEnactResult): PumpEnactResult = run().also {
        rig.runQueue()
        rig.minutes(5)
    }

    @Test
    fun `the loop's temp basals reach the pump, twelve steps in a row`() {
        rig.ready()
        val steps = listOf<Pair<String, () -> PumpEnactResult>>(
            "a high temp" to { rig.absolute(HIGH, LOOP_MINUTES, enforceNew = false) },
            "the same high temp again" to { rig.absolute(HIGH, LOOP_MINUTES, enforceNew = false) },
            "a zero temp while the high temp runs" to { rig.absolute(0.0, LOOP_MINUTES, enforceNew = false) },
            "the same zero temp again" to { rig.absolute(0.0, LOOP_MINUTES, enforceNew = false) },
            "the dialog at the base rate while the zero temp runs" to { rig.absolute(BASE / 100.0, LOOP_MINUTES) },
            "the dialog at the base rate with no temp" to { rig.absolute(BASE / 100.0, LOOP_MINUTES) },
            "a zero temp" to { rig.absolute(0.0, LOOP_MINUTES, enforceNew = false) },
            "a high temp while the zero temp runs" to { rig.absolute(HIGH, LOOP_MINUTES, enforceNew = false) },
            "the dialog at the base rate while the high temp runs" to { rig.absolute(BASE / 100.0, LOOP_MINUTES) },
            "a high temp" to { rig.absolute(HIGH, LOOP_MINUTES, enforceNew = false) },
            "back to the base rate" to { rig.cancel(enforceNew = false) },
            "back to the base rate with no temp" to { rig.cancel(enforceNew = false) }
        )
        val enacted = mutableListOf<Boolean>()
        for ((name, run) in steps) {
            val result = run()
            rig.runQueue()
            assertWithMessage(name).that(result.success).isTrue()
            rig.checkTempBasal(name)
            enacted += result.enacted
        }
        assertThat(rig.status()).contains("YpsoReadHistory")
        rig.checkTempBasal("status read")
        assertThat(enacted).containsExactly(true, false, true, false, true, false, true, true, true, true, true, true).inOrder()
        assertThat(rig.records().map { it.rate }).containsExactly(200.0, 0.0, 0.0, 200.0, 200.0).inOrder()
        assertThat(rig.records().zipWithNext().all { (a, b) -> a.end <= b.timestamp }).isTrue()
    }

    @Test
    fun `a temp basal whose answer is lost is known after a status read`() {
        rig.ready()
        assertThat(rig.emulator.loseAnswer(EmulatedCommand.TEMP_BASAL_START)).isTrue()

        val result = rig.absolute(TEMP, TEMP_MINUTES)

        assertWithMessage("the fault fired: the answer was lost, and the pump runs it").that(result.success).isFalse()
        assertThat(result.comment).startsWith("${R.string.ypsopump_tbr_start_unknown}")
        assertThat(rig.pump.state(linkUp = false).tempBasal).isNotNull()
        assertThat(rig.records()).isEmpty()
        assertThat(rig.queuedNames()).containsExactly("YpsoReadHistory", "Status").inOrder()
        assertThat(rig.runQueue()).containsExactly("YpsoReadHistory", "Status", "YpsoReadHistory").inOrder()
        rig.checkTempBasal()
        assertThat(rig.records()).hasSize(1)
    }

    @Test
    fun `a temp basal cancel whose answer is lost is known after a status read`() {
        rig.ready()
        startedAsTheScenarioDoes()
        assertThat(rig.emulator.loseAnswer(EmulatedCommand.TEMP_BASAL_STOP)).isTrue()

        val result = rig.cancel()

        assertWithMessage("the fault fired: the answer was lost, and the pump ended it").that(result.comment).startsWith("${R.string.ypsopump_tbr_stop_unknown}")
        assertThat(rig.pump.state(linkUp = false).tempBasal).isNull()
        assertThat(result.success).isFalse()
        rig.seconds(LOST_ANSWER_SECONDS)
        assertThat(rig.runQueue()).containsExactly("Status", "YpsoReadHistory").inOrder()
        rig.status()
        rig.checkTempBasal("right after the scenario's status read and its history read")
    }

    @Test
    fun `a temp basal cancel whose check is lost too is known after a status read`() {
        rig.ready()
        startedAsTheScenarioDoes()
        assertThat(rig.emulator.loseAnswer(EmulatedCommand.TEMP_BASAL_STOP)).isTrue()
        assertThat(rig.emulator.loseAnswer(EmulatedCommand.STATUS)).isTrue()

        rig.cancel()
        assertWithMessage("the pump ended the temp basal").that(rig.pump.state(linkUp = false).tempBasal).isNull()
        assertThat(rig.records().single().end).isGreaterThan(rig.phone)
        rig.seconds(LOST_ANSWER_SECONDS)
        val first = rig.runQueue()
        assertWithMessage("the fault fired: the driver's status read got no answer and queued nothing").that(first).containsExactly("Status")
        rig.seconds(LOST_ANSWER_SECONDS)
        rig.status()
        rig.status()
        rig.checkTempBasal("right after the scenario's two status reads and their history reads")
    }

    /**
     * The scenario's temp basal and the history read it queues, as the shared scenario runs them through the queue: the
     * next step follows within seconds, not minutes, so a record given a whole minute would still run at its check.
     */
    private fun startedAsTheScenarioDoes() {
        assertThat(rig.absolute(TEMP, TEMP_MINUTES).success).isTrue()
        rig.runQueue()
        rig.seconds(HISTORY_READ_SECONDS)
        rig.checkTempBasal()
    }

    @Test
    fun `a lost temp basal is known as the pump runs it`() {
        rig.ready()
        assertThat(rig.emulator.loseCommand(EmulatedCommand.TEMP_BASAL_START)).isTrue()

        val result = rig.absolute(LOW, TEMP_MINUTES)

        assertWithMessage("the fault fired: the pump runs none").that(rig.pump.state(linkUp = false).tempBasal).isNull()
        assertThat(result.success).isEqualTo(rig.pump.state(linkUp = false).tempBasal != null)
        rig.runQueue()
        rig.status()
        rig.checkTempBasal()
        assertThat(rig.aaps.allBasals.filter { it.temporaryId != null }.map { it.valid }).containsExactly(false)
    }

    @Test
    fun `a temp basal cancel that is lost keeps the temp basal`() {
        rig.ready()
        assertThat(step { rig.absolute(TEMP, TEMP_MINUTES) }.success).isTrue()
        assertThat(rig.emulator.loseCommand(EmulatedCommand.TEMP_BASAL_STOP)).isTrue()

        val result = rig.cancel()

        assertWithMessage("the fault fired: the pump still runs it").that(rig.pump.state(linkUp = false).tempBasal).isNotNull()
        assertThat(result.success).isFalse()
        rig.runQueue()
        rig.status()
        rig.checkTempBasal()
    }

    @Test
    fun `a pump switched away and back keeps its temp basal, once`() {
        rig.ready()
        assertThat(step { rig.absolute(LOW, TEMP_MINUTES) }.success).isTrue()
        assertThat(rig.pump.state(linkUp = false).tempBasal).isNotNull()
        rig.checkTempBasal()

        rig.plugin.setPluginEnabledBlocking(PluginType.PUMP, false)
        rig.aaps.connectNewPump(endRunning = true)
        assertWithMessage("AAPS ended it at the switch").that(rig.aaps.basalAt(rig.phone)).isNull()
        rig.seconds(20)
        rig.plugin.setPluginEnabledBlocking(PluginType.PUMP, true)
        rig.aaps.connectNewPump(endRunning = true)

        assertThat(rig.pump.state(linkUp = false).tempBasal).isNotNull()
        rig.runQueue()
        rig.status()
        rig.checkTempBasal()
        val running = rig.records().filter { it.end > rig.phone }
        assertThat(running).hasSize(1)
        val before = rig.operations()
        rig.status()
        assertWithMessage("operations of one status read and its history read").that(rig.operations() - before).isEqualTo(OPERATIONS_PER_STATUS_READ)
        rig.checkTempBasal()
        assertThat(rig.records().filter { it.end > rig.phone }).hasSize(1)
    }

    private companion object {

        const val FILE = "ypso_temp_basal_scenario_test.db"
        const val BASE = 50
        const val HIGH = 1.0
        const val TEMP = 1.0
        const val LOW = 0.25
        const val LOOP_MINUTES = 30
        const val TEMP_MINUTES = 30

        /** As on an Android emulator through the queue: a history read after a command, and a lost answer's wait. */
        const val HISTORY_READ_SECONDS = 4
        const val LOST_ANSWER_SECONDS = 8

        /** One status read, and a history read with nothing new but the running temporary basal's row: the scan's 5 and that row. */
        const val OPERATIONS_PER_STATUS_READ = 1 + 5 + 1
    }
}
