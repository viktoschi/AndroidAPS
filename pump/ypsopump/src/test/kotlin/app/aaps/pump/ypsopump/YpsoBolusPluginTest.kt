package app.aaps.pump.ypsopump

import app.aaps.core.data.model.BS
import app.aaps.core.data.plugin.PluginType
import app.aaps.core.interfaces.notifications.AlarmSound
import app.aaps.core.interfaces.notifications.NotificationAction
import app.aaps.core.interfaces.notifications.NotificationId
import app.aaps.core.interfaces.notifications.NotificationLevel
import app.aaps.core.interfaces.pump.DetailedBolusInfo
import app.aaps.core.interfaces.pump.PumpEnactResult
import app.aaps.core.interfaces.pump.emulator.EmulatedCommand
import app.aaps.core.interfaces.queue.Command
import app.aaps.pump.ypsopump.bolus.BolusRecords
import app.aaps.pump.ypsopump.bolus.YpsoBoluses
import app.aaps.pump.ypsopump.driver.YpsoProblem
import app.aaps.pump.ypsopump.history.FakeAaps
import app.aaps.pump.ypsopump.history.pumpId
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.BOLUS_START_STOP
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.BOLUS_STATUS
import app.aaps.pump.ypsopump.protocol.YpsoChecksum
import app.aaps.pump.ypsopump.protocol.ble.GattWrite
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.eq
import org.mockito.kotlin.verify
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Standard boluses through the plugin on the emulator, with the phone's and the pump's time virtual: what reaches the
 * pump, what AAPS counts at each step, and what the caller is told. The pump gives 0.555 U/s, and its bolus status
 * shows a standard bolus as it was 0.6 s before, delivering until 0.6 s after its end.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class YpsoBolusPluginTest {

    private val context = RuntimeEnvironment.getApplication()
    private val rigs = mutableListOf<TempBasalRig>()
    private val rig = rig(FILE)
    private val pump get() = rig.pump

    @After
    fun tearDown() = rigs.forEach { it.close() }

    private fun rig(file: String) = TempBasalRig(context, RATES, file).also { rigs += it }

    private fun TempBasalRig.bolusWrites(): Int = radio.writesOf(BOLUS_START_STOP)

    private fun TempBasalRig.given(): List<Double> = pump.state(linkUp = false).boluses

    private fun TempBasalRig.waiting(): Int = ledger.bolusAttempts.all(serial).size

    private fun TempBasalRig.record(): FakeAaps.Bolus = aaps.validBoluses.single()

    /** The pump id of the newest row the driver holds, which is the bolus's when nothing came after it. */
    private fun TempBasalRig.newestRowId(): Long = ledger.newest(serial)!!.pumpId

    private fun PumpEnactResult.saysThat(text: Int) = assertWithMessage(comment).that(comment).startsWith("$text")

    /** Stop as core presses it: the progress first, then the driver. */
    private fun TempBasalRig.pressStop() {
        progress.stopPressed()
        plugin.stopBolusDelivering()
    }

    /** Stop pressed, from another thread, while the command pauses after the pump has given [units]. */
    private fun TempBasalRig.stopInPauseAt(units: Double) {
        var pressed = false
        plugin.pause = { millis ->
            if (!pressed && progress.state.value!!.delivered.cU >= units) {
                pressed = true
                pressStop()
                yield()
            }
            phone += millis
        }
    }

    @Test
    fun `an odd amount reaches the pump as asked and gives one record bound to its row, with success`() {
        rig.ready()
        val statusReads = rig.radio.readsOf(BOLUS_STATUS)

        val result = rig.bolus(2.3)

        assertWithMessage(result.comment).that(result.success).isTrue()
        assertThat(result.enacted).isTrue()
        assertThat(result.bolusDelivered).isEqualTo(2.3)
        assertThat(rig.given()).containsExactly(2.3)
        assertThat(rig.record().amount).isEqualTo(2.3)
        assertThat(rig.record().pumpId).isEqualTo(rig.newestRowId())
        assertThat(rig.waiting()).isEqualTo(0)
        assertThat(rig.progress.state.value!!.delivered.cU).isEqualTo(2.3)
        // 2.3 U runs 4.14 s and shows until 4.74 s. The read at 4 s shows 1.88 U, so the rest at 0.555 U/s is due at 4.76 s.
        assertWithMessage("one read before the write, one a second from the write while it shows, one when the rest is due; none by the history read")
            .that(rig.radio.readsOf(BOLUS_STATUS) - statusReads).isEqualTo(7)
        assertWithMessage("the command read history itself").that(rig.queuedNames()).isEmpty()
    }

    private class Refusal(val name: String, val text: Int, val units: Double = 1.0, val args: String = "", val setup: TempBasalRig.() -> Unit)

    @Test
    fun `each refusal sends nothing to the pump and leaves AAPS no record`() {
        val refusals = listOf(
            Refusal("above 30 U", R.string.ypsopump_bolus_out_of_range, units = 30.1) { ready() },
            Refusal("rounds to 0", R.string.ypsopump_bolus_out_of_range, units = 0.04) { ready() },
            Refusal("restart not acknowledged", R.string.ypsopump_tbr_restart) {
                ready()
                emulator.reboot()
            },
            Refusal("in Stop", R.string.ypsopump_tbr_pump_stopped) {
                ready()
                pump.suspendOnPump(true)
            },
            Refusal("at 0 U", R.string.ypsopump_tbr_no_insulin) {
                ready()
                pump.suspendOnPump(true)
                assertThat(pump.changeCartridge(0.0)).isTrue()
                pump.suspendOnPump(false)
            },
            Refusal("a standard bolus delivering", R.string.ypsopump_bolus_running) {
                ready()
                assertThat(pump.bolusOnPump(5.0)).isTrue()
            },
            Refusal("more than the pump holds", R.string.ypsopump_bolus_above_level, units = 2.0, args = " 1.5") {
                ready()
                pump.suspendOnPump(true)
                assertThat(pump.changeCartridge(1.5)).isTrue()
                pump.suspendOnPump(false)
            },
            Refusal("AAPS takes no record", R.string.ypsopump_bolus_not_recorded) {
                ready()
                aaps.registeredFrom = Long.MAX_VALUE
            }
        )
        refusals.forEachIndexed { index, refusal ->
            val rig = rig("$FILE-$index")
            refusal.setup(rig)
            val given = rig.given()

            val result = rig.bolus(refusal.units)

            assertWithMessage("${refusal.name}: ${result.comment}").that(result.success).isFalse()
            assertWithMessage(refusal.name).that(result.comment).startsWith("${refusal.text}${refusal.args}")
            assertWithMessage("${refusal.name}: written").that(rig.bolusWrites()).isEqualTo(0)
            assertWithMessage("${refusal.name}: given").that(rig.given()).isEqualTo(given)
            assertWithMessage("${refusal.name}: records").that(rig.aaps.allBoluses).isEmpty()
            assertWithMessage("${refusal.name}: attempts").that(rig.waiting()).isEqualTo(0)
        }
    }

    @Test
    fun `a bolus that ends before the first status read is bound and reported`() {
        rig.ready()
        rig.radio.afterWrite = { c, _ -> if (c == BOLUS_START_STOP) rig.seconds(2) }

        val result = rig.bolus(0.5)

        assertWithMessage(result.comment).that(result.success).isTrue()
        assertThat(result.bolusDelivered).isEqualTo(0.5)
        assertThat(rig.record().amount).isEqualTo(0.5)
        assertThat(rig.record().pumpId).isEqualTo(rig.newestRowId())
    }

    @Test
    fun `a bolus before the pump's history was first read reads it first, and its row binds it`() {
        rig.pair()
        rig.clearQueue()
        assertThat(rig.ledger.newest(rig.serial)).isNull()

        val result = rig.bolus(1.0)

        assertWithMessage(result.comment).that(result.success).isTrue()
        assertThat(rig.record().amount).isEqualTo(1.0)
        assertThat(rig.record().pumpId).isEqualTo(rig.newestRowId())
        assertThat(rig.waiting()).isEqualTo(0)
    }

    @Test
    fun `a bolus whose row AAPS does not take is not reported as given, and stays counted in full`() {
        rig.ready()
        rig.radio.afterWrite = { c, _ -> if (c == BOLUS_START_STOP) rig.aaps.registeredFrom = Long.MAX_VALUE }

        val result = rig.bolus(2.0)

        assertThat(result.success).isFalse()
        result.saysThat(R.string.ypsopump_bolus_unknown)
        assertThat(rig.record().amount).isEqualTo(2.0)
    }

    @Test
    fun `a lost answer gives a failure, the requested amount counted, and the amount given after the queued read`() {
        rig.ready()
        assertThat(rig.emulator.loseAnswer(EmulatedCommand.BOLUS_START)).isTrue()

        val result = rig.bolus(2.0, BS.Type.SMB)

        assertThat(result.success).isFalse()
        result.saysThat(R.string.ypsopump_bolus_unknown)
        assertThat(result.comment).contains(" 2.0 ")
        assertThat(rig.record().amount).isEqualTo(2.0)
        assertThat(rig.record().type).isEqualTo(BS.Type.SMB)
        assertThat(rig.queuedNames()).containsExactly("Status")
        rig.seconds(5)
        rig.runQueue()
        assertThat(rig.given()).containsExactly(2.0)
        assertThat(rig.record().amount).isEqualTo(2.0)
        assertThat(rig.record().pumpId).isEqualTo(rig.newestRowId())
        assertThat(rig.waiting()).isEqualTo(0)
    }

    @Test
    fun `a lost start gives a failure, the requested amount counted, and 0 U after the queued read`() {
        rig.ready()
        assertThat(rig.emulator.loseCommand(EmulatedCommand.BOLUS_START)).isTrue()

        val result = rig.bolus(1.0)

        result.saysThat(R.string.ypsopump_bolus_unknown)
        assertThat(rig.record().amount).isEqualTo(1.0)
        rig.seconds(5)
        rig.runQueue()
        assertThat(rig.given()).isEmpty()
        assertThat(rig.record().amount).isEqualTo(0.0)
        assertThat(rig.waiting()).isEqualTo(0)
    }

    @Test
    fun `a bolus after one whose start was lost settles that one first, so that it is not taken for it`() {
        rig.ready()
        assertThat(rig.emulator.loseCommand(EmulatedCommand.BOLUS_START)).isTrue()
        rig.bolus(0.5).saysThat(R.string.ypsopump_bolus_unknown)
        rig.seconds(5)
        rig.radio.afterWrite = { c, _ -> if (c == BOLUS_START_STOP) rig.seconds(2) }

        val result = rig.bolus(0.5)

        assertWithMessage(result.comment).that(result.success).isTrue()
        assertThat(rig.aaps.allBoluses.map { it.amount }).containsExactly(0.0, 0.5).inOrder()
        assertThat(rig.aaps.allBoluses.last().pumpId).isEqualTo(rig.newestRowId())
    }

    /** The pump answers 130 only to values out of its range, which the driver never sends: the radio answers in its place. */
    @Test
    fun `a bolus the pump refuses is set to 0 U at once`() {
        rig.ready()
        rig.radio.answerWrite = { if (it == BOLUS_START_STOP) GattWrite.Status(130) else null }

        val result = rig.bolus(1.0)

        result.saysThat(R.string.ypsopump_bolus_not_given)
        assertThat(result.comment).endsWith("refused with 130")
        assertThat(rig.record().amount).isEqualTo(0.0)
        assertThat(rig.waiting()).isEqualTo(0)
        assertThat(rig.queuedNames()).isEmpty()
    }

    /** A menu bolus that starts between the command's status read and its write: the pump refuses the write with 135. */
    @Test
    fun `a bolus the pump refuses with 135 is set to 0 U at once, and the menu bolus is its own record`() {
        rig.ready()
        val preWrite = rig.radio.readsOf(BOLUS_STATUS) + 1
        rig.radio.afterRead = { c, n -> if (c == BOLUS_STATUS && n == preWrite) assertThat(pump.bolusOnPump(2.0)).isTrue() }

        val result = rig.bolus(1.0)

        rig.radio.afterRead = { _, _ -> }
        result.saysThat(R.string.ypsopump_bolus_not_given)
        assertThat(result.comment).endsWith("refused with 135")
        assertThat(rig.record().amount).isEqualTo(0.0)
        assertThat(rig.waiting()).isEqualTo(0)
        rig.seconds(10)
        rig.status()
        assertThat(rig.given()).containsExactly(2.0)
        assertThat(rig.aaps.validBoluses.map { it.amount }).containsExactly(0.0, 2.0)
    }

    @Test
    fun `a write that throws before it reached the pump is counted until a later read sets it to 0 U`() {
        rig.ready()
        rig.radio.answerWrite = { if (it == BOLUS_START_STOP) throw IllegalStateException("the radio failed") else null }

        assertThat(runCatching { rig.bolus(1.0) }.exceptionOrNull()).hasMessageThat().isEqualTo("the radio failed")

        rig.radio.answerWrite = { null }
        assertThat(rig.record().amount).isEqualTo(1.0)
        rig.seconds(2)
        rig.status()
        assertThat(rig.given()).isEmpty()
        assertThat(rig.record().amount).isEqualTo(0.0)
        assertThat(rig.waiting()).isEqualTo(0)
    }

    @Test
    fun `a link lost during the bolus is counted once, at what the pump gave`() {
        rig.ready()
        val firstFollow = rig.radio.readsOf(BOLUS_STATUS) + 2
        rig.radio.afterRead = { c, n -> if (c == BOLUS_STATUS && n == firstFollow) rig.emulator.breakLink() }

        val result = rig.bolus(3.0)

        rig.radio.afterRead = { _, _ -> }
        result.saysThat(R.string.ypsopump_bolus_unknown)
        assertThat(rig.record().amount).isEqualTo(3.0)
        assertThat(rig.queuedNames()).containsExactly("Status")
        rig.seconds(5)
        rig.runQueue()
        assertThat(rig.given()).containsExactly(3.0)
        assertThat(rig.record().amount).isEqualTo(3.0)
        assertThat(rig.record().pumpId).isEqualTo(rig.newestRowId())
    }

    @Test
    fun `a key rejected while the bolus is followed is reported as for any other read`() {
        rig.ready()
        rig.radio.afterWrite = { c, _ -> if (c == BOLUS_START_STOP) rig.pump.exchangeKey() }

        rig.bolus(3.0).saysThat(R.string.ypsopump_bolus_unknown)

        assertThat(rig.plugin.driver.problem.value).isEqualTo(YpsoProblem.KEY_REJECTED)
        verify(rig.notificationManager).post(eq(NotificationId.PUMP_ERROR), any<String>(), eq(NotificationLevel.URGENT), eq(0), anyOrNull<AlarmSound>(), any<List<NotificationAction>>(), anyOrNull<() -> Boolean>())
    }

    /** Stopped right after the second read, which is a second after the write: 0.555 U, which the pump gives as 0.55 U. */
    @Test
    fun `a pump Stop during the bolus gives a failure with the part the pump gave`() {
        rig.ready()
        val secondFollow = rig.radio.readsOf(BOLUS_STATUS) + 3
        rig.radio.afterRead = { c, n -> if (c == BOLUS_STATUS && n == secondFollow) pump.suspendOnPump(true) }

        val result = rig.bolus(5.0)

        rig.radio.afterRead = { _, _ -> }
        assertThat(result.success).isFalse()
        assertThat(result.enacted).isTrue()
        assertThat(result.comment).isEqualTo("${R.string.ypsopump_bolus_partly} 0.55 5.0")
        assertThat(result.bolusDelivered).isEqualTo(0.55)
        assertThat(rig.given()).containsExactly(0.55)
        assertThat(rig.aaps.validBoluses.map { it.amount }).containsExactly(0.55)
    }

    /**
     * The status read shows 2.0 U, then a minute of basal at 0.8 U/h leaves 1.9867 U before the write: the pump gives
     * what its count holds in 0.01 U steps, 1.98 U, and stops itself.
     */
    @Test
    fun `a bolus larger than the pump's count gives a failure with the part the pump gave`() {
        rig.ready()
        pump.suspendOnPump(true)
        assertThat(pump.changeCartridge(2.0)).isTrue()
        pump.suspendOnPump(false)
        val preWrite = rig.radio.readsOf(BOLUS_STATUS) + 1
        rig.radio.afterRead = { c, n -> if (c == BOLUS_STATUS && n == preWrite) rig.minutes(1) }

        val result = rig.bolus(2.0)

        rig.radio.afterRead = { _, _ -> }
        assertThat(result.success).isFalse()
        assertThat(result.enacted).isTrue()
        assertThat(result.comment).isEqualTo("${R.string.ypsopump_bolus_partly} 1.98 2.0")
        assertThat(result.bolusDelivered).isEqualTo(1.98)
        assertThat(rig.given()).containsExactly(1.98)
        assertThat(rig.aaps.validBoluses.map { it.amount }).containsExactly(1.98)
    }

    @Test
    fun `a bolus the pump stops before it gave any is not enacted`() {
        rig.ready()
        rig.radio.afterWrite = { c, _ -> if (c == BOLUS_START_STOP) pump.suspendOnPump(true) }

        val result = rig.bolus(2.0)

        assertThat(result.comment).isEqualTo("${R.string.ypsopump_bolus_partly} 0.0 2.0")
        assertThat(result.enacted).isFalse()
    }

    @Test
    fun `the texts give amounts in insulin units, and the result what the pump gave in its own`() {
        rig.ready()
        rig.concentration = 2.0

        val result = rig.bolus(1.0)

        assertThat(result.comment).isEqualTo("${R.string.ypsopump_bolus_given} 2.0")
        assertThat(result.bolusDelivered).isEqualTo(1.0)
    }

    @Test
    fun `AAPS stopped and started again after the write leaves one record, bound to the bolus's row`() {
        rig.ready()
        rig.radio.afterWrite = { c, _ ->
            if (c == BOLUS_START_STOP) {
                rig.radio.afterWrite = { _, _ -> }
                rig.plugin.setPluginEnabledBlocking(PluginType.PUMP, false)
            }
        }

        val result = rig.bolus(2.0)

        result.saysThat(R.string.ypsopump_bolus_unknown)
        assertThat(rig.record().amount).isEqualTo(2.0)
        rig.plugin.setPluginEnabledBlocking(PluginType.PUMP, true)
        rig.seconds(5)
        rig.runQueue()
        rig.status()
        assertThat(rig.given()).containsExactly(2.0)
        assertThat(rig.record().amount).isEqualTo(2.0)
        assertThat(rig.record().pumpId).isEqualTo(rig.newestRowId())
        assertThat(rig.waiting()).isEqualTo(0)
    }

    @Test
    fun `a menu bolus seconds after one of AAPS is its own record`() {
        rig.ready()
        assertThat(rig.bolus(1.0).success).isTrue()
        rig.seconds(3)
        assertThat(pump.bolusOnPump(2.0)).isTrue()
        rig.seconds(5)

        rig.status()

        assertThat(rig.aaps.validBoluses.map { it.amount }).containsExactly(1.0, 2.0)
        assertThat(rig.aaps.validBoluses.map { it.pumpId }.distinct()).hasSize(2)
    }

    @Test
    fun `a menu bolus half a minute before a short one of AAPS is its own record, and the bolus of AAPS is reported in full`() {
        rig.ready()
        assertThat(pump.bolusOnPump(0.3)).isTrue()
        rig.seconds(30)
        rig.radio.afterWrite = { c, _ -> if (c == BOLUS_START_STOP) rig.seconds(2) }

        val result = rig.bolus(0.5, BS.Type.SMB)

        assertWithMessage(result.comment).that(result.success).isTrue()
        assertThat(result.bolusDelivered).isEqualTo(0.5)
        assertThat(rig.aaps.validBoluses.map { it.amount to (it.temporaryId != null) }).containsExactly(0.3 to false, 0.5 to true)
    }

    @Test
    fun `a start the pump's status shows late is followed until it shows, and reported in full`() {
        rig.ready()
        assertThat(pump.bolusOnPump(0.5)).isTrue()
        rig.seconds(3)
        val firstFollow = rig.radio.readsOf(BOLUS_STATUS) + 2
        rig.radio.rewrite = { c, n, body -> if (c == BOLUS_STATUS && n == firstFollow) YpsoChecksum.append(ByteArray(FAST_BLOCK) + body.copyOfRange(FAST_BLOCK, body.size - YpsoChecksum.SIZE)) else null }

        val result = rig.bolus(3.0)

        assertWithMessage(result.comment).that(result.success).isTrue()
        assertThat(result.bolusDelivered).isEqualTo(3.0)
        assertThat(rig.aaps.validBoluses.map { it.amount to (it.temporaryId != null) }).containsExactly(0.5 to false, 3.0 to true)
    }

    @Test
    fun `an idle status whose read began before a start would show does not end the following`() {
        rig.ready()
        val firstFollow = rig.radio.readsOf(BOLUS_STATUS) + 2
        rig.radio.rewrite = { c, n, body ->
            if (c == BOLUS_STATUS && n == firstFollow) {
                rig.phone += BolusRecords.START_SHOWS_MILLIS
                YpsoChecksum.append(ByteArray(FAST_BLOCK) + body.copyOfRange(FAST_BLOCK, body.size - YpsoChecksum.SIZE))
            } else null
        }

        val result = rig.bolus(3.0)

        assertWithMessage(result.comment).that(result.success).isTrue()
        assertThat(result.bolusDelivered).isEqualTo(3.0)
    }

    @Test
    fun `a step of the phone's clock during a bolus does not end its following`() {
        rig.ready()
        var step = 0L
        rig.plugin.now = { rig.phone + step }
        rig.plugin.pause = { millis ->
            rig.phone += millis
            step = 30_000
        }

        val result = rig.bolus(5.0)

        assertWithMessage(result.comment).that(result.success).isTrue()
        assertThat(result.bolusDelivered).isEqualTo(5.0)
    }

    @Test
    fun `a pump restart between the bolus and its row still gives one record`() {
        rig.ready()
        assertThat(rig.emulator.loseAnswer(EmulatedCommand.BOLUS_START)).isTrue()
        rig.bolus(2.0).saysThat(R.string.ypsopump_bolus_unknown)
        rig.seconds(5)
        rig.emulator.reboot()

        rig.runQueue()

        assertThat(rig.plugin.driver.restartSeen).isFalse()
        assertThat(rig.given()).containsExactly(2.0)
        assertThat(rig.aaps.validBoluses.map { it.amount }).containsExactly(2.0)
        assertThat(rig.record().pumpId).isNotNull()
        assertThat(rig.waiting()).isEqualTo(0)
    }

    /**
     * The status shows 0.555 U/s × (t − 0.6 s), read once a second from the write: the read at 5 s is the first to show
     * 2.0 U or more. The stop comes in the pause after it and the cancel goes out at once, at 5 s, when the pump has
     * given 2.775 U, which it gives as 2.77 U: more than the status showed.
     */
    @Test
    fun `a stop during a bolus stops the pump at once, and AAPS counts the part it gave, with success`() {
        rig.ready()
        rig.stopInPauseAt(2.0)

        val result = rig.bolus(5.0)

        assertWithMessage(result.comment).that(result.success).isTrue()
        assertThat(result.bolusDelivered).isEqualTo(2.77)
        assertThat(result.comment).isEqualTo("${R.string.ypsopump_bolus_stopped} 2.77 5.0")
        assertThat(rig.given()).containsExactly(2.77)
        assertThat(rig.bolusWrites()).isEqualTo(2)
        assertThat(rig.aaps.validBoluses.map { it.amount }).containsExactly(2.77)
    }

    @Test
    fun `after a stop the pump accepted, the next status read follows at the shortest pause`() {
        rig.ready()
        rig.stopInPauseAt(2.0)
        var cancelledAt: Long? = null
        var readAt: Long? = null
        rig.radio.afterWrite = { c, _ -> if (c == BOLUS_START_STOP && rig.bolusWrites() == 2) cancelledAt = rig.phone }
        rig.radio.afterRead = { c, _ -> if (c == BOLUS_STATUS && cancelledAt != null && readAt == null) readAt = rig.phone }

        rig.bolus(5.0)

        assertThat(readAt!! - cancelledAt!!).isEqualTo(YpsoBoluses.MIN_POLL_MILLIS)
    }

    /** The pump took the cancel at 5 s, as in the stop during a bolus: 2.77 U. */
    @Test
    fun `a stop whose answer is lost is not sent again, and the queued read counts the part the pump gave`() {
        rig.ready()
        assertThat(rig.emulator.loseAnswer(EmulatedCommand.BOLUS_STOP)).isTrue()
        rig.stopInPauseAt(2.0)

        val result = rig.bolus(5.0)

        result.saysThat(R.string.ypsopump_bolus_unknown)
        assertThat(result.comment).contains("stop: ")
        assertThat(rig.queuedNames()).containsExactly("Status")
        rig.seconds(5)
        rig.runQueue()
        assertThat(rig.bolusWrites()).isEqualTo(2)
        assertThat(rig.given()).containsExactly(2.77)
        assertThat(rig.aaps.validBoluses.map { it.amount }).containsExactly(2.77)
    }

    @Test
    fun `a stop that never reaches the pump leaves the bolus counted in full`() {
        rig.ready()
        assertThat(rig.emulator.loseCommand(EmulatedCommand.BOLUS_STOP)).isTrue()
        rig.stopInPauseAt(2.0)

        val result = rig.bolus(5.0)

        result.saysThat(R.string.ypsopump_bolus_unknown)
        assertThat(rig.queuedNames()).containsExactly("Status")
        rig.seconds(5)
        rig.runQueue()
        assertThat(rig.bolusWrites()).isEqualTo(2)
        assertThat(rig.given()).containsExactly(5.0)
        assertThat(rig.aaps.validBoluses.map { it.amount }).containsExactly(5.0)
    }

    /** Core marks the stop before it calls the driver, which can come before the command began, or while it reads. */
    @Test
    fun `a stop asked for before the write sends nothing and leaves AAPS no record`() {
        rig.ready()
        val preWrite = rig.radio.readsOf(BOLUS_STATUS) + 1
        rig.radio.afterRead = { c, n -> if (c == BOLUS_STATUS && n == preWrite) rig.plugin.stopBolusDelivering() }
        val whileReading = rig.bolus(1.0)
        rig.radio.afterRead = { _, _ -> }
        val beforeCommand = rig.command {
            rig.progress.start(1.0, isSMB = false)
            rig.progress.stopPressed()
            deliverTreatment(DetailedBolusInfo().apply { insulin = 1.0 })
        }

        for (result in listOf(whileReading, beforeCommand)) {
            assertThat(result.success).isFalse()
            assertThat(result.comment).isEqualTo("${R.string.ypsopump_bolus_stopped_before_sent}")
        }
        assertThat(rig.bolusWrites()).isEqualTo(0)
        assertThat(rig.aaps.allBoluses).isEmpty()
    }

    /** In the 3 U bolus the read at 3 s is the first to show 1.0 U or more (1.33 U): cancelled at 3 s, 1.665 U, given as 1.66 U. */
    @Test
    fun `a stop asked for when no bolus runs, or during an earlier bolus, leaves the next bolus whole`() {
        rig.ready()
        rig.plugin.stopBolusDelivering()
        assertWithMessage("after a stop with no bolus").that(rig.bolus(1.0).bolusDelivered).isEqualTo(1.0)
        rig.stopInPauseAt(1.0)
        rig.bolus(3.0)
        rig.seconds(5)

        val result = rig.bolus(2.0)

        assertWithMessage(result.comment).that(result.success).isTrue()
        assertThat(result.bolusDelivered).isEqualTo(2.0)
        assertThat(rig.given()).containsExactly(1.0, 1.66, 2.0).inOrder()
    }

    /**
     * The cancel follows the answer with no time between, so the pump has given 0.555 U/s × 0 s: nothing. The first
     * status read after the write does not show the bolus yet.
     */
    @Test
    fun `a stop asked for while the bolus is written is sent once the pump accepts it, before any status read`() {
        rig.ready()
        val firstFollow = rig.radio.readsOf(BOLUS_STATUS) + 2
        rig.radio.rewrite = { c, n, body -> if (c == BOLUS_STATUS && n == firstFollow) YpsoChecksum.append(ByteArray(FAST_BLOCK) + body.copyOfRange(FAST_BLOCK, body.size - YpsoChecksum.SIZE)) else null }
        var readsAtCancel: Int? = null
        rig.radio.afterWrite = { c, _ ->
            if (c == BOLUS_START_STOP && rig.bolusWrites() == 1) rig.pressStop()
            if (c == BOLUS_START_STOP && rig.bolusWrites() == 2) readsAtCancel = rig.radio.readsOf(BOLUS_STATUS)
        }

        val result = rig.bolus(3.0)

        assertWithMessage("bolus status reads before the cancel").that(readsAtCancel).isEqualTo(firstFollow - 1)
        assertWithMessage(result.comment).that(result.success).isTrue()
        assertThat(result.comment).isEqualTo("${R.string.ypsopump_bolus_stopped} 0.0 3.0")
        assertThat(result.bolusDelivered).isEqualTo(0.0)
        assertThat(rig.given()).containsExactly(0.0)
        assertThat(rig.aaps.validBoluses.map { it.amount }).containsExactly(0.0)
    }

    @Test
    fun `a removal waits for a bolus, an SMB or an extended bolus command that runs`() = runBlocking<Unit> {
        for (type in listOf(Command.CommandType.BOLUS, Command.CommandType.SMB_BOLUS, Command.CommandType.EXTENDEDBOLUS)) {
            val rig = rig("$FILE-$type")
            rig.ready()
            val runs = AtomicBoolean(true)
            val asked = Channel<Unit>(Channel.UNLIMITED)
            rig.running = { it == type && runs.get().also { running -> if (running) asked.trySend(Unit) } }

            val removal = rig.plugin.removePump()
            withTimeout(5_000) { repeat(2) { asked.receive() } }
            assertWithMessage("$type").that(rig.plugin.identity).isNotNull()

            runs.set(false)
            removal.join()
            assertWithMessage("$type").that(rig.plugin.identity).isNull()
        }
    }

    private companion object {

        const val FILE = "ypso_bolus_plugin_test.db"

        /** Status, sequence, injected and total of the fast block, at the start of the bolus status. */
        const val FAST_BLOCK = 13
        val RATES = List(24) { 80 }
    }
}
