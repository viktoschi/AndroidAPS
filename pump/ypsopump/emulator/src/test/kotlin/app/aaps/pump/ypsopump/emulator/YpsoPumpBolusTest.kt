package app.aaps.pump.ypsopump.emulator

import app.aaps.core.interfaces.pump.emulator.EmulatedExtendedBolus
import app.aaps.core.interfaces.pump.emulator.EmulatorSpeed
import app.aaps.pump.ypsopump.protocol.BolusBlock
import app.aaps.pump.ypsopump.protocol.BolusNotification
import app.aaps.pump.ypsopump.protocol.BolusState
import app.aaps.pump.ypsopump.protocol.HistoryEvent
import app.aaps.pump.ypsopump.protocol.HistoryRow
import app.aaps.pump.ypsopump.protocol.NotifiedState
import app.aaps.pump.ypsopump.protocol.PumpMode
import app.aaps.pump.ypsopump.protocol.Reservoir
import app.aaps.pump.ypsopump.protocol.RunningBolusKind
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic
import app.aaps.pump.ypsopump.protocol.YpsoChecksum
import app.aaps.pump.ypsopump.protocol.YpsoCommands
import app.aaps.pump.ypsopump.protocol.YpsoHistory
import app.aaps.pump.ypsopump.protocol.YpsoStatus
import app.aaps.pump.ypsopump.protocol.YpsoWriteStatus
import app.aaps.pump.ypsopump.protocol.ble.MessageWrite
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.time.LocalDateTime

class YpsoPumpBolusTest {

    private suspend fun Phone.bolus(centiUnits: Int): MessageWrite =
        send(YpsoCharacteristic.BOLUS_START_STOP, YpsoCommands.standardBolus(centiUnits).ok())

    private suspend fun Phone.extended(centiUnits: Int, minutes: Int): MessageWrite =
        send(YpsoCharacteristic.BOLUS_START_STOP, YpsoCommands.extendedBolus(centiUnits, minutes).ok())

    private suspend fun Phone.combination(centiUnits: Int, immediate: Int, minutes: Int): MessageWrite =
        send(YpsoCharacteristic.BOLUS_START_STOP, rawBolus(centiUnits, minutes, immediate, BolusBlock.SLOW.wire))

    private suspend fun Phone.cancel(block: BolusBlock): MessageWrite = send(YpsoCharacteristic.BOLUS_START_STOP, YpsoCommands.cancelBolus(block))

    private fun rawBolus(total: Int, minutes: Int, immediate: Int, type: Int): ByteArray =
        YpsoChecksum.append(u32(total.toLong()) + u32(minutes.toLong()) + u32(immediate.toLong()) + type.toByte())

    private fun List<ByteArray>.decoded(): List<BolusNotification> = map { YpsoStatus.decodeBolusNotification(it).ok() }

    @Test
    fun `a standard bolus's row becomes a done row with what it gave`() = runTest {
        val phone = Phone(this)
        phone.connect()
        assertThat(phone.bolus(200)).isEqualTo(MessageWrite.Accepted)
        val running = phone.newestRow()
        assertThat(YpsoHistory.classify(running).ok()).isEqualTo(HistoryEvent.BolusRunning(RunningBolusKind.STANDARD))
        val status = phone.bolusStatus()
        assertThat(status.fast.state).isEqualTo(BolusState.DELIVERING)
        assertThat(status.fast.sequence).isEqualTo(running.sequence)
        assertThat(status.fast.totalCentiUnits).isEqualTo(200)
        assertThat(phone.transport.state().bolusRunning).isTrue()

        delay(5_000)
        val done = phone.newestRow()
        assertThat(done.sequence).isEqualTo(running.sequence)
        assertThat(done.pumpSeconds).isEqualTo(running.pumpSeconds)
        assertThat(YpsoHistory.classify(done).ok()).isEqualTo(HistoryEvent.StandardBolusDone(200))
        assertThat(phone.transport.state().boluses).containsExactly(2.0)
        assertThat(phone.transport.state().bolusRunning).isFalse()
    }

    @Test
    fun `the captured status of a standard bolus part-way comes out byte for byte`() = runTest {
        val captured = openCapture(
            "16f3acace3ecf191ddee5ed9ee45ace6623ac820", "26fe19fa093ece03b74a64aa1ab77460f5639f0c",
            "364628a046607b3a256d74b530607667fcd2d6bc", "46da93dc66b343f802f00115694846b6540c0193",
            "564e142a7b7ecaa5401f305d46cd1070e1141569", "6655"
        )
        val phone = Phone(this)
        phone.pump.configure { nextSequence = 47496 }
        phone.connect()
        phone.bolus(100)
        // Frame 1 of the read comes one frame later; status shows the 0.79 U given by 0.6 s before.
        delay(1_970)
        assertThat(phone.read(YpsoCharacteristic.BOLUS_STATUS).toHex()).isEqualTo(captured.toHex())
    }

    @Test
    fun `the captured status of a square bolus at minute 5 comes out byte for byte`() = runTest {
        val captured = openCapture(
            "162aef7aef8d1ee70091e30be64c4f54bdd07e93", "264467606e7b25b4f2c018a24be1b1ee4d66ffbd",
            "36a7ab1f0ffd7a704de7d790eaa6bdaf6353907d", "46b91d8c53981741309c7e55eb5f1bbed1c76391",
            "56cba6317e5d2f0399f885f866fc790db5fb6760", "666a"
        )
        val phone = Phone(this)
        phone.pump.configure { nextSequence = 47494 }
        phone.connect()
        phone.extended(50, 15)
        delay(5 * 60_000L + 10_000)
        assertThat(phone.read(YpsoCharacteristic.BOLUS_STATUS).toHex()).isEqualTo(captured.toHex())
    }

    @Test
    fun `the captured notifications of a square bolus cancelled and a standard bolus come out byte for byte`() = runTest {
        val phone = Phone(this)
        phone.pump.configure {
            nextSequence = 48108
            notificationCounter = 0x5d
        }
        phone.connect()
        phone.listen()
        phone.extended(50, 15)
        delay(60_000)
        phone.cancel(BolusBlock.SLOW)
        delay(2_000)
        phone.bolus(10)
        delay(2_000)
        assertThat(phone.notifications.map { it.toHex() }).containsExactly(
            "000000000001ecbb00005d45f1", "000000000004ecbb00005e543c",
            "01edbb000000000000005f4fb3", "04edbb000000000000006055ed"
        ).inOrder()
    }

    @Test
    fun `the bolus sequence is the history sequence, and other events take numbers in between`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.bolus(10)
        delay(1_000)
        val first = phone.newestRow().sequence
        phone.send(YpsoCharacteristic.TEMP_BASAL_START_STOP, YpsoCommands.startTempBasal(150, 30).ok())
        phone.bolus(10)
        val second = phone.bolusStatus().fast.sequence
        assertThat(second).isEqualTo(first + 2)
        assertThat(phone.newestRow().sequence).isEqualTo(second)
    }

    @Test
    fun `a finished block reads idle with its sequence and amounts cleared, whether completed or stopped`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.bolus(100)
        delay(3_000)
        val completed = phone.bolusStatus()
        assertThat(completed.fast.state).isEqualTo(BolusState.IDLE)
        assertThat(completed.fast.sequence).isEqualTo(0)
        assertThat(completed.fast.totalCentiUnits).isEqualTo(0)
        phone.bolus(500)
        phone.cancel(BolusBlock.FAST)
        delay(1_000)
        assertThat(phone.bolusStatus().fast).isEqualTo(completed.fast)
    }

    @Test
    fun `the end notification is the same for completion and for a stop, about a second after delivery stops`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.listen()
        phone.bolus(100)
        delay(2_500)
        assertThat(phone.notifications).hasSize(1)
        delay(1_000)
        assertThat(phone.notifications).hasSize(2)
        phone.bolus(500)
        delay(500)
        phone.cancel(BolusBlock.FAST)
        delay(2_000)
        val (completedStart, completed, stoppedStart, stopped) = phone.notifications.decoded()
        assertThat(completedStart).isEqualTo(BolusNotification(NotifiedState.STARTED, completedStart.fastSequence, NotifiedState.IDLE, 0))
        assertThat(completed).isEqualTo(completedStart.copy(fastState = NotifiedState.ENDED))
        assertThat(stoppedStart).isEqualTo(BolusNotification(NotifiedState.STARTED, stoppedStart.fastSequence, NotifiedState.IDLE, 0))
        assertThat(stopped).isEqualTo(stoppedStart.copy(fastState = NotifiedState.ENDED))
        assertThat(phone.notifications).hasSize(4)
    }

    @Test
    fun `a bolus stopped part-way records what it gave, and the pump counts only that`() = runTest {
        val phone = Phone(this)
        phone.pump.configure { reservoir = 10_000.0 }
        phone.connect()
        phone.bolus(500)
        delay(3_000)
        assertThat(phone.cancel(BolusBlock.FAST)).isEqualTo(MessageWrite.Accepted)
        val given = (YpsoHistory.classify(phone.newestRow()).ok() as HistoryEvent.StandardBolusDone).deliveredCentiUnits
        assertThat(given).isIn(150..200)
        assertThat(phone.transport.state().boluses).containsExactly(given / 100.0)
        // The basal of those seconds as well.
        assertThat(phone.transport.state().reservoir!!).isWithin(0.02).of(100.0 - given / 100.0)
    }

    @Test
    fun `a stop on another link stops the bolus too`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.bolus(500)
        phone.transport.breakLink()
        phone.connect()
        assertThat(phone.cancel(BolusBlock.FAST)).isEqualTo(MessageWrite.Accepted)
        assertThat(phone.transport.state().boluses.single()).isLessThan(5.0)
    }

    @Test
    fun `at FAST speed 2 U runs a second, and status still shows a small bolus at the first read`() = runTest {
        val phone = Phone(this)
        phone.transport.speed = EmulatorSpeed.FAST
        phone.connect()
        phone.bolus(10)
        assertThat(phone.bolusStatus().fast.state).isEqualTo(BolusState.DELIVERING)
        delay(2_000)
        phone.bolus(200)
        delay(400)
        assertThat(phone.newestRow().type).isEqualTo(19)
        delay(600)
        assertThat(phone.newestRow().type).isEqualTo(2)
    }

    @Test
    fun `the answer to a write goes out before the notification it sets off`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.transport.enableNotifications(YpsoCharacteristic.BOLUS_NOTIFICATION)
        var answered = false
        var answeredWhenNotified: Boolean? = null
        val listener = launch(UnconfinedTestDispatcher(testScheduler)) {
            phone.transport.notifications(YpsoCharacteristic.BOLUS_NOTIFICATION).first()
            answeredWhenNotified = answered
        }
        phone.bolus(100)
        answered = true
        listener.join()
        assertThat(answeredWhenNotified).isTrue()
    }

    @Test
    fun `notifications reach only a phone that enabled them on the link that is up`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.listen()
        phone.bolus(500)
        delay(100)
        phone.transport.breakLink()
        delay(10_000)
        phone.connect()
        phone.listen()
        delay(1_000)
        assertThat(phone.notifications).hasSize(1)
    }

    @Test
    fun `a bolus is refused in Stop and while another bolus delivers, and nothing is written`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.bolus(500)
        val rows = phone.rowsWritten()
        assertThat(phone.bolus(100).code).isEqualTo(135)
        assertThat(phone.extended(100, 30).code).isEqualTo(YpsoPumpEmulator.UNNAMED_REFUSAL)
        assertThat(phone.rowsWritten()).isEqualTo(rows)
        delay(10_000)
        phone.pump.suspendOnPump(true)
        val stopped = phone.rowsWritten()
        assertThat(phone.bolus(100).code).isEqualTo(135)
        assertThat(phone.extended(100, 30).code).isEqualTo(YpsoPumpEmulator.UNNAMED_REFUSAL)
        assertThat(phone.rowsWritten()).isEqualTo(stopped)
        assertThat(phone.transport.state().boluses).containsExactly(5.0)

        assertThat(phone.pump.suspendOnPump(false)).isTrue()
        assertThat(phone.extended(100, 30)).isEqualTo(MessageWrite.Accepted)
        val square = phone.rowsWritten()
        assertThat(phone.extended(100, 30).code).isEqualTo(YpsoPumpEmulator.UNNAMED_REFUSAL)
        assertThat(phone.rowsWritten()).isEqualTo(square)
        assertThat(phone.cancel(BolusBlock.SLOW)).isEqualTo(MessageWrite.Accepted)
        assertThat(phone.combination(100, 50, 15)).isEqualTo(MessageWrite.Accepted)
        val combination = phone.rowsWritten()
        assertThat(phone.bolus(100).code).isEqualTo(YpsoPumpEmulator.UNNAMED_REFUSAL)
        assertThat(phone.rowsWritten()).isEqualTo(combination)
    }

    @Test
    fun `a standard bolus with its total also in the combination field gets 130 and gives nothing`() = runTest {
        val phone = Phone(this)
        phone.connect()
        val rows = phone.rowsWritten()
        assertThat(phone.send(YpsoCharacteristic.BOLUS_START_STOP, rawBolus(100, 0, 100, BolusBlock.FAST.wire)))
            .isEqualTo(MessageWrite.FinalFrameStatus(YpsoWriteStatus.VALUE_INVALID))
        assertThat(phone.rowsWritten()).isEqualTo(rows)
        assertThat(phone.transport.state().bolusRunning).isFalse()
    }

    @Test
    fun `amounts at and beyond the boundaries`() = runTest {
        val phone = Phone(this)
        phone.transport.speed = EmulatorSpeed.FAST
        phone.pump.configure { reservoir = 20_000.0 }
        phone.connect()
        assertThat(phone.send(YpsoCharacteristic.BOLUS_START_STOP, rawBolus(3010, 0, 0, 1)).code).isEqualTo(130)
        assertThat(phone.send(YpsoCharacteristic.BOLUS_START_STOP, rawBolus(5, 0, 0, 1)).code).isEqualTo(YpsoPumpEmulator.UNNAMED_REFUSAL)
        assertThat(phone.send(YpsoCharacteristic.BOLUS_START_STOP, rawBolus(15, 0, 0, 1)).code).isEqualTo(YpsoPumpEmulator.UNNAMED_REFUSAL)
        assertThat(phone.transport.state().boluses).isEmpty()
        assertThat(phone.bolus(3000)).isEqualTo(MessageWrite.Accepted)
        delay(20_000)
        assertThat(phone.bolus(10)).isEqualTo(MessageWrite.Accepted)
        delay(1_000)
        assertThat(phone.transport.state().boluses).containsExactly(30.0, 0.1).inOrder()
    }

    @Test
    fun `extended durations run from 15 minutes to 12 hours in 15-minute steps`() = runTest {
        val phone = Phone(this)
        phone.connect()
        assertThat(phone.send(YpsoCharacteristic.BOLUS_START_STOP, rawBolus(100, 10, 0, 2)).code).isEqualTo(YpsoPumpEmulator.UNNAMED_REFUSAL)
        assertThat(phone.send(YpsoCharacteristic.BOLUS_START_STOP, rawBolus(100, 20, 0, 2)).code).isEqualTo(YpsoPumpEmulator.UNNAMED_REFUSAL)
        assertThat(phone.send(YpsoCharacteristic.BOLUS_START_STOP, rawBolus(100, 735, 0, 2)).code).isEqualTo(YpsoPumpEmulator.UNNAMED_REFUSAL)
        assertThat(phone.extended(100, 720)).isEqualTo(MessageWrite.Accepted)
        assertThat(phone.transport.state().extendedBolus).isEqualTo(EmulatedExtendedBolus(1.0, 720))
    }

    @Test
    fun `a standard bolus starts while a square bolus runs and both deliver and finish on their own`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.extended(100, 30)
        val square = phone.newestRow()
        delay(60_000)
        assertThat(phone.bolus(100)).isEqualTo(MessageWrite.Accepted)
        val standard = phone.newestRow()
        assertThat(standard.sequence).isNotEqualTo(square.sequence)
        assertThat(YpsoHistory.classify(standard).ok()).isEqualTo(HistoryEvent.BolusRunning(RunningBolusKind.STANDARD))
        val both = phone.bolusStatus()
        assertThat(both.fast.state).isEqualTo(BolusState.DELIVERING)
        assertThat(both.fast.sequence).isEqualTo(standard.sequence)
        assertThat(both.slow.state).isEqualTo(BolusState.DELIVERING)
        assertThat(both.slow.sequence).isEqualTo(square.sequence)
        delay(1_000)
        val done = phone.rows(2)
        assertThat(done[0].sequence).isEqualTo(standard.sequence)
        assertThat(YpsoHistory.classify(done[0]).ok()).isEqualTo(HistoryEvent.StandardBolusDone(100))
        assertThat(done[1].sequence).isEqualTo(square.sequence)
        assertThat(YpsoHistory.classify(done[1]).ok()).isEqualTo(HistoryEvent.BolusRunning(RunningBolusKind.EXTENDED))
        assertThat(phone.transport.state().extendedBolus).isEqualTo(EmulatedExtendedBolus(1.0, 30))
    }

    @Test
    fun `a square bolus uses the slow block and ends as a done row with its minutes`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.extended(150, 30)
        val running = phone.newestRow()
        assertThat(YpsoHistory.classify(running).ok()).isEqualTo(HistoryEvent.BolusRunning(RunningBolusKind.EXTENDED))
        val status = phone.bolusStatus()
        assertThat(status.fast.state).isEqualTo(BolusState.IDLE)
        assertThat(status.slow.state).isEqualTo(BolusState.DELIVERING)
        assertThat(status.slow.sequence).isEqualTo(running.sequence)
        delay(30 * 60_000L + 1_000)
        assertThat(YpsoHistory.classify(phone.newestRow()).ok()).isEqualTo(HistoryEvent.ExtendedBolusDone(150, 30))
        assertThat(phone.transport.state().extendedBolus).isNull()
    }

    @Test
    fun `a cancelled square bolus records what it gave and the whole minutes it ran`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.extended(300, 60)
        delay(20 * 60_000L + 30_000)
        assertThat(phone.cancel(BolusBlock.SLOW)).isEqualTo(MessageWrite.Accepted)
        assertThat(YpsoHistory.classify(phone.newestRow()).ok()).isEqualTo(HistoryEvent.ExtendedBolusDone(108, 20))
    }

    @Test
    fun `a combination bolus runs in the slow block with its immediate part, and ends as a combination row`() = runTest {
        val phone = Phone(this)
        phone.connect()
        assertThat(phone.combination(100, 50, 15)).isEqualTo(MessageWrite.Accepted)
        assertThat(YpsoHistory.classify(phone.newestRow()).ok()).isEqualTo(HistoryEvent.BolusRunning(RunningBolusKind.COMBINATION))
        delay(2_000)
        val slow = phone.bolusStatus().slow
        assertThat(slow.state).isEqualTo(BolusState.IMMEDIATE_PART_FINISHED)
        assertThat(slow.immediateInjectedCentiUnits).isEqualTo(50)
        assertThat(slow.immediateTotalCentiUnits).isEqualTo(50)
        assertThat(slow.totalCentiUnits).isEqualTo(100)
        assertThat(slow.minutesProgrammed).isEqualTo(15)
        delay(15 * 60_000L)
        assertThat(YpsoHistory.classify(phone.newestRow()).ok()).isEqualTo(HistoryEvent.CombinationBolusDone(100, 50, 15))
    }

    @Test
    fun `a bolus on the pump's menu is logged as any bolus and sends no notification`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.listen()
        assertThat(phone.transport.bolusOnPump(0.5)).isTrue()
        delay(3_000)
        assertThat(YpsoHistory.classify(phone.newestRow()).ok()).isEqualTo(HistoryEvent.StandardBolusDone(50))
        assertThat(phone.transport.state().boluses).containsExactly(0.5)
        assertThat(phone.notifications).isEmpty()
    }

    @Test
    fun `square and combination boluses on the pump's menu run in the slow block and finish their rows in place`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.listen()
        assertThat(phone.pump.squareBolusOnPump(1.0, 30)).isTrue()
        val square = phone.newestRow()
        assertThat(YpsoHistory.classify(square).ok()).isEqualTo(HistoryEvent.BolusRunning(RunningBolusKind.EXTENDED))
        assertThat(phone.pump.combinationBolusOnPump(1.0, 0.4, 15)).isFalse()
        delay(30 * 60_000L + 1_000)
        assertThat(YpsoHistory.classify(phone.rows(1).single()).ok()).isEqualTo(HistoryEvent.ExtendedBolusDone(100, 30))

        assertThat(phone.pump.combinationBolusOnPump(1.0, 0.4, 15)).isTrue()
        val combination = phone.newestRow()
        assertThat(YpsoHistory.classify(combination).ok()).isEqualTo(HistoryEvent.BolusRunning(RunningBolusKind.COMBINATION))
        delay(15 * 60_000L + 1_000)
        val done = phone.newestRow()
        assertThat(done.sequence).isEqualTo(combination.sequence)
        assertThat(done.pumpSeconds).isEqualTo(combination.pumpSeconds)
        assertThat(YpsoHistory.classify(done).ok()).isEqualTo(HistoryEvent.CombinationBolusDone(100, 40, 15))
        assertThat(phone.notifications).isEmpty()
    }

    @Test
    fun `the menu takes a slow bolus only on its steps and with the immediate part below the total`() = runTest {
        val phone = Phone(this)
        phone.connect()
        assertThat(phone.pump.squareBolusOnPump(1.0, 20)).isFalse()
        assertThat(phone.pump.squareBolusOnPump(1.05, 30)).isFalse()
        assertThat(phone.pump.squareBolusOnPump(1.0, 735)).isFalse()
        assertThat(phone.pump.combinationBolusOnPump(1.0, 1.0, 30)).isFalse()
        assertThat(phone.pump.combinationBolusOnPump(1.0, 0.45, 30)).isFalse()
        phone.transport.suspendOnPump(true)
        assertThat(phone.pump.squareBolusOnPump(1.0, 30)).isFalse()
        assertThat(phone.transport.state().extendedBolus).isNull()
    }

    @Test
    fun `a pump Stop ends a running bolus with what it gave`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.bolus(500)
        delay(2_000)
        phone.transport.suspendOnPump(true)
        val (stop, ended) = phone.rows(2)
        assertThat(YpsoHistory.classify(stop).ok()).isEqualTo(HistoryEvent.PumpStopped)
        assertThat((YpsoHistory.classify(ended).ok() as HistoryEvent.StandardBolusDone).deliveredCentiUnits).isLessThan(500)
        assertThat(phone.transport.state().bolusRunning).isFalse()
    }

    @Test
    fun `a standard bolus stopped on the pump sends its end notification a second later, with no phone traffic`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.listen()
        phone.bolus(2000)
        delay(2_000)
        phone.pump.suspendOnPump(true)
        delay(900)
        assertThat(phone.notifications).hasSize(1)
        delay(200)
        assertThat(phone.notifications.decoded().map { it.fastState }).containsExactly(NotifiedState.STARTED, NotifiedState.ENDED).inOrder()
    }

    @Test
    fun `a square bolus stopped on the pump sends its end notification a second later, with no phone traffic`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.listen()
        phone.extended(200, 120)
        delay(60_000)
        phone.transport.suspendOnPump(true)
        delay(900)
        assertThat(phone.notifications).hasSize(1)
        delay(200)
        assertThat(phone.notifications.decoded().map { it.slowState }).containsExactly(NotifiedState.STARTED, NotifiedState.ENDED).inOrder()
    }

    @Test
    fun `a pump Stop ends an extended bolus with what it gave, rewriting its row before the Stop row`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.extended(300, 60)
        val started = phone.newestRow()
        delay(20 * 60_000L + 30_000)
        phone.transport.suspendOnPump(true)
        val (stop, ended) = phone.rows(2)
        assertThat(YpsoHistory.classify(stop).ok()).isEqualTo(HistoryEvent.PumpStopped)
        assertThat(ended.sequence).isEqualTo(started.sequence)
        assertThat(YpsoHistory.classify(ended).ok()).isEqualTo(HistoryEvent.ExtendedBolusDone(108, 20))
        assertThat(phone.transport.state().extendedBolus).isNull()
    }

    @Test
    fun `notifications do not reach a link that did not enable them`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.listen()
        phone.transport.breakLink()
        phone.connect()
        val unasked = mutableListOf<ByteArray>()
        backgroundScope.launch { phone.transport.notifications(YpsoCharacteristic.BOLUS_NOTIFICATION).collect { unasked += it } }
        assertThat(phone.bolus(100)).isEqualTo(MessageWrite.Accepted)
        delay(3_000)
        assertThat(unasked).isEmpty()
        assertThat(phone.notifications).isEmpty()
    }

    @Test
    fun `a slow bolus larger than the count is refused and writes no row`() = runTest {
        val phone = Phone(this)
        phone.pump.configure { reservoir = 500.0 }
        phone.connect()
        val rows = phone.rowsWritten()
        assertThat(phone.extended(510, 30).code).isEqualTo(YpsoPumpEmulator.UNNAMED_REFUSAL)
        assertThat(phone.rowsWritten()).isEqualTo(rows)
        assertThat(phone.bolus(400)).isEqualTo(MessageWrite.Accepted)
    }

    @Test
    fun `an extended bolus whose immediate part is at or above its total is refused`() = runTest {
        val phone = Phone(this)
        phone.connect()
        val rows = phone.rowsWritten()
        assertThat(phone.combination(100, 100, 15).code).isEqualTo(YpsoPumpEmulator.UNNAMED_REFUSAL)
        assertThat(phone.combination(100, 110, 15).code).isEqualTo(YpsoPumpEmulator.UNNAMED_REFUSAL)
        assertThat(phone.rowsWritten()).isEqualTo(rows)
        assertThat(phone.combination(100, 90, 15)).isEqualTo(MessageWrite.Accepted)
    }

    @Test
    fun `a bolus row is stamped with the pump clock when the bolus starts`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.setPumpClock(LocalDateTime.of(2026, 12, 15, 10, 0, 0))
        phone.bolus(100)
        assertThat(phone.newestRow().pumpWallClock).isEqualTo(LocalDateTime.of(2026, 12, 15, 10, 0, 0))
    }

    private suspend fun Phone.tempBasal(percent: Int, minutes: Int): MessageWrite =
        send(YpsoCharacteristic.TEMP_BASAL_START_STOP, YpsoCommands.startTempBasal(percent, minutes).ok())

    private fun HistoryRow.raw(): List<Int> = listOf(type, value1, value2, value3)

    @Test
    fun `S2 the first status read after the answer shows even a bolus of a tenth of a unit delivering`() = runTest {
        val phone = Phone(this)
        phone.connect()
        assertThat(phone.bolus(10)).isEqualTo(MessageWrite.Accepted)
        delay(550)
        val fast = phone.bolusStatus().fast
        assertThat(fast.state).isEqualTo(BolusState.DELIVERING)
        assertThat(fast.sequence).isEqualTo(phone.newestRow().sequence)
    }

    @Test
    fun `S4 a standard bolus of 2 U ends 3 point 6 s after its start, at 0,555 U per second`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.bolus(200)
        delay(3_200)
        assertThat(phone.newestRow().type).isEqualTo(19)
        delay(600)
        assertThat(phone.newestRow().raw()).containsExactly(2, 200, 0, 0).inOrder()
    }

    @Test
    fun `S5 the running row of a standard bolus holds the programmed amount and becomes type 2 in place`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.bolus(200)
        val running = phone.newestRow()
        assertThat(running.raw()).containsExactly(19, 200, 0, 0).inOrder()
        delay(10_000)
        val done = phone.newestRow()
        assertThat(done.raw()).containsExactly(2, 200, 0, 0).inOrder()
        assertThat(done.sequence).isEqualTo(running.sequence)
        assertThat(done.pumpSeconds).isEqualTo(running.pumpSeconds)
    }

    @Test
    fun `S6 the row is final while status still reads the bolus delivering`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.bolus(10)
        delay(400)
        assertThat(phone.bolusStatus().fast.state).isEqualTo(BolusState.DELIVERING)
        assertThat(phone.newestRow().raw()).containsExactly(2, 10, 0, 0).inOrder()
        delay(1_000)
        assertThat(phone.bolusStatus().fast.state).isEqualTo(BolusState.IDLE)
    }

    @Test
    fun `C1 a cancel of the fast block with nothing running is accepted and changes nothing`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.bolus(10)
        delay(4_000)
        val rows = phone.rowsWritten()
        val last = phone.newestRow()
        assertThat(phone.cancel(BolusBlock.FAST)).isEqualTo(MessageWrite.Accepted)
        assertThat(phone.rowsWritten()).isEqualTo(rows)
        assertThat(phone.newestRow()).isEqualTo(last)
        assertThat(phone.transport.state().boluses).containsExactly(0.1)
        phone.extended(100, 30)
        assertThat(phone.cancel(BolusBlock.FAST)).isEqualTo(MessageWrite.Accepted)
        assertThat(phone.transport.state().extendedBolus).isNotNull()
    }

    @Test
    fun `R1 R2 a standard bolus is refused with 135 while the fast block delivers and in Stop, with no row`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.bolus(500)
        val rows = phone.rowsWritten()
        assertThat(phone.bolus(10).code).isEqualTo(135)
        assertThat(phone.rowsWritten()).isEqualTo(rows)
        delay(20_000)
        assertThat(phone.transport.state().boluses).containsExactly(5.0)
        phone.pump.suspendOnPump(true)
        val stopped = phone.rowsWritten()
        val level = phone.transport.state().reservoir
        assertThat(phone.bolus(10).code).isEqualTo(135)
        assertThat(phone.rowsWritten()).isEqualTo(stopped)
        assertThat(phone.transport.state().reservoir).isEqualTo(level)
        assertThat(phone.bolusStatus().fast.state).isEqualTo(BolusState.IDLE)
    }

    @Test
    fun `R4 a standard bolus above 30 U is refused with 130 and gives nothing`() = runTest {
        val phone = Phone(this)
        phone.pump.configure { reservoir = 5_000.0 }
        phone.connect()
        val rows = phone.rowsWritten()
        assertThat(phone.send(YpsoCharacteristic.BOLUS_START_STOP, rawBolus(3010, 0, 0, BolusBlock.FAST.wire)).code).isEqualTo(130)
        assertThat(phone.rowsWritten()).isEqualTo(rows)
        assertThat(phone.transport.state().bolusRunning).isFalse()
    }

    @Test
    fun `E1 a bolus above the count gives what the count holds, and the pump stops itself with no Stop row`() = runTest {
        val phone = Phone(this)
        phone.pump.configure { reservoir = 226.5 }
        phone.connect()
        assertThat(phone.bolus(500)).isEqualTo(MessageWrite.Accepted)
        val rows = phone.rowsWritten()
        delay(10_000)
        assertThat(phone.newestRow().raw()).containsExactly(2, 226, 0, 0).inOrder()
        assertThat(phone.rowsWritten()).isEqualTo(rows)
        val status = phone.systemStatus()
        assertThat(status.mode).isEqualTo(PumpMode.STOPPED)
        assertThat(status.reservoir).isEqualTo(Reservoir.Level(0))
        assertThat(status.basalCentiUnitsPerHour).isEqualTo(0)
        assertThat(status.tempBasalPercent).isEqualTo(100)
        assertThat(status.tempBasalMinutesRemaining).isEqualTo(0)
        assertThat(phone.bolusStatus().fast.state).isEqualTo(BolusState.IDLE)
        assertThat(phone.transport.state().boluses).containsExactly(2.26)

        assertThat(phone.bolus(10).code).isEqualTo(135)
        assertThat(phone.tempBasal(0, 15).code).isEqualTo(135)
        assertThat(phone.send(YpsoCharacteristic.TEMP_BASAL_START_STOP, YpsoCommands.stopTempBasal())).isEqualTo(MessageWrite.Accepted)
        assertThat(phone.rowsWritten()).isEqualTo(rows)
        assertThat(phone.systemStatus().tempBasalPercent).isEqualTo(100)
    }

    @Test
    fun `X1 X4 the running rows of square and combination boluses hold the programmed amounts and minutes`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.extended(100, 30)
        assertThat(phone.newestRow().raw()).containsExactly(1, 100, 30, 0).inOrder()
        phone.cancel(BolusBlock.SLOW)
        phone.combination(400, 300, 30)
        assertThat(phone.newestRow().raw()).containsExactly(17, 400, 300, 30).inOrder()
    }

    @Test
    fun `X2 X3 a square bolus gives a first portion at once and nothing more in its first minute, and a cancel records it`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.extended(100, 30)
        delay(2_000)
        assertThat(phone.bolusStatus().slow.injectedCentiUnits).isEqualTo(9)
        delay(18_600)
        assertThat(phone.cancel(BolusBlock.SLOW)).isEqualTo(MessageWrite.Accepted)
        assertThat(phone.newestRow().raw()).containsExactly(3, 9, 0, 0).inOrder()

        phone.extended(100, 30)
        delay(59_000)
        assertThat(phone.bolusStatus().slow.injectedCentiUnits).isEqualTo(9)
        delay(2_000)
        phone.cancel(BolusBlock.SLOW)
        assertThat(phone.newestRow().raw()).containsExactly(3, 9, 1, 0).inOrder()
    }

    @Test
    fun `X5 a combination's immediate part reads state 1 on the slow block, then state 3, and its extended part gives a first tenth at minute 3`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.combination(400, 300, 30)
        delay(2_000)
        val immediate = phone.bolusStatus()
        assertThat(immediate.fast.state).isEqualTo(BolusState.IDLE)
        assertThat(immediate.slow.state).isEqualTo(BolusState.DELIVERING)
        assertThat(immediate.slow.immediateInjectedCentiUnits).isIn(1L..299L)
        assertThat(immediate.slow.injectedCentiUnits).isEqualTo(immediate.slow.immediateInjectedCentiUnits)
        delay(8_000)
        val extended = phone.bolusStatus().slow
        assertThat(extended.state).isEqualTo(BolusState.IMMEDIATE_PART_FINISHED)
        assertThat(extended.injectedCentiUnits).isEqualTo(300)
        assertThat(extended.immediateInjectedCentiUnits).isEqualTo(300)
        delay(3 * 60_000L - 11_000)
        assertThat(phone.bolusStatus().slow.injectedCentiUnits).isEqualTo(300)
        delay(2_000)
        assertThat(phone.bolusStatus().slow.injectedCentiUnits).isEqualTo(310)
    }

    @Test
    fun `X6 a cancelled combination records what it gave, its immediate part and its minutes`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.combination(100, 30, 30)
        delay(6 * 60_000L + 50_000)
        assertThat(phone.cancel(BolusBlock.SLOW)).isEqualTo(MessageWrite.Accepted)
        assertThat(phone.newestRow().raw()).containsExactly(18, 44, 30, 6).inOrder()
    }

    @Test
    fun `X7 a standard bolus starts in the extended part of a combination, and both go on`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.combination(100, 30, 30)
        val combination = phone.newestRow()
        delay(3 * 60_000L)
        assertThat(phone.bolus(10)).isEqualTo(MessageWrite.Accepted)
        delay(5_000)
        val (standard, running) = phone.rows(2)
        assertThat(standard.raw()).containsExactly(2, 10, 0, 0).inOrder()
        assertThat(running.sequence).isEqualTo(combination.sequence)
        assertThat(running.type).isEqualTo(17)
        assertThat(phone.bolusStatus().slow.state).isEqualTo(BolusState.IMMEDIATE_PART_FINISHED)
    }
}
