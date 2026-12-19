package app.aaps.pump.ypsopump.emulator

import app.aaps.core.interfaces.pump.emulator.EmulatedAlarm
import app.aaps.core.interfaces.pump.emulator.EmulatedCommand
import app.aaps.core.interfaces.pump.emulator.EmulatedTempBasal
import app.aaps.core.interfaces.pump.emulator.EmulatorSpeed
import app.aaps.pump.ypsopump.protocol.BolusBlock
import app.aaps.pump.ypsopump.protocol.BolusState
import app.aaps.pump.ypsopump.protocol.CounterTail
import app.aaps.pump.ypsopump.protocol.NotifiedState
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic
import app.aaps.pump.ypsopump.protocol.YpsoCommands
import app.aaps.pump.ypsopump.protocol.YpsoStatus
import app.aaps.pump.ypsopump.protocol.ble.GattConnect
import app.aaps.pump.ypsopump.protocol.ble.GattLink
import app.aaps.pump.ypsopump.protocol.ble.MessageRead
import app.aaps.pump.ypsopump.protocol.ble.MessageWrite
import app.aaps.pump.ypsopump.protocol.ble.readMessage
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.time.ZoneOffset

class YpsoPumpControlTest {

    private suspend fun Phone.bolus(centiUnits: Int): MessageWrite =
        send(YpsoCharacteristic.BOLUS_START_STOP, YpsoCommands.standardBolus(centiUnits).ok())

    @Test
    fun `hooks the pump cannot do return false`() = runTest {
        val transport = Phone(this).transport
        EmulatedAlarm.entries.forEach { assertThat(transport.raise(it)).isFalse() }
        assertThat(transport.stopNextBolusAt(0.5)).isFalse()
        assertThat(transport.loseCommand(EmulatedCommand.BASAL_PROFILE)).isFalse()
        assertThat(transport.loseAnswer(EmulatedCommand.BASAL_PROFILE)).isFalse()
    }

    @Test
    fun `a lost bolus command gives no bolus, writes no row, uses no counter, and the link is abandoned`() = runTest {
        val phone = Phone(this)
        phone.connect()
        val rows = phone.rowsWritten()
        val counter = phone.counter
        assertThat(phone.transport.loseCommand(EmulatedCommand.BOLUS_START)).isTrue()
        assertThat(phone.bolus(100)).isInstanceOf(MessageWrite.UnknownOutcome::class.java)
        assertThat(phone.transport.link.value).isEqualTo(GattLink.Abandoned)
        phone.connect()
        assertThat(phone.rowsWritten()).isEqualTo(rows)
        assertThat(phone.transport.state().bolusRunning).isFalse()
        assertThat(phone.send(YpsoCharacteristic.EVENT_INDEX, YpsoCommands.selectEvent(0).ok(), counter = counter).code).isEqualTo(0)
    }

    @Test
    fun `a bolus whose answer is lost is given`() = runTest {
        val phone = Phone(this)
        phone.connect()
        assertThat(phone.transport.loseAnswer(EmulatedCommand.BOLUS_START)).isTrue()
        assertThat(phone.bolus(100)).isInstanceOf(MessageWrite.UnknownOutcome::class.java)
        assertThat(phone.transport.state().boluses).containsExactly(1.0)
    }

    @Test
    fun `faults name the command by what it does and fire in the order they were set`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.transport.loseAnswer(EmulatedCommand.TEMP_BASAL_STOP)
        phone.transport.loseAnswer(EmulatedCommand.STATUS)
        assertThat(phone.transport.readMessage(YpsoCharacteristic.SYSTEM_STATUS)).isInstanceOf(MessageRead.Received::class.java)
        assertThat(phone.send(YpsoCharacteristic.TEMP_BASAL_START_STOP, YpsoCommands.startTempBasal(150, 30).ok())).isEqualTo(MessageWrite.Accepted)
        assertThat(phone.send(YpsoCharacteristic.TEMP_BASAL_START_STOP, YpsoCommands.stopTempBasal())).isInstanceOf(MessageWrite.UnknownOutcome::class.java)
        assertThat(phone.transport.state().tempBasal).isNull()
        phone.connect()
        assertThat(phone.transport.readMessage(YpsoCharacteristic.BOLUS_STATUS)).isInstanceOf(MessageRead.UnknownOutcome::class.java)
    }

    @Test
    fun `every read of what the pump runs now is a status read, and a lost answer still uses a read counter`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.read(YpsoCharacteristic.SYSTEM_DATE)
        val before = phone.lastTail!!.counter
        phone.transport.loseCommand(EmulatedCommand.STATUS)
        assertThat(phone.transport.readMessage(YpsoCharacteristic.SYSTEM_STATUS)).isInstanceOf(MessageRead.UnknownOutcome::class.java)
        phone.connect()
        phone.transport.loseAnswer(EmulatedCommand.STATUS)
        assertThat(phone.transport.readMessage(YpsoCharacteristic.BOLUS_STATUS)).isInstanceOf(MessageRead.UnknownOutcome::class.java)
        phone.connect()
        phone.read(YpsoCharacteristic.SYSTEM_DATE)
        assertThat(phone.lastTail!!.counter).isEqualTo(before + 2)
    }

    @Test
    fun `a lost temporary basal start is not started, and the pump counts what it received`() = runTest {
        val phone = Phone(this)
        phone.connect()
        val commands = phone.transport.state().commands
        phone.transport.loseCommand(EmulatedCommand.TEMP_BASAL_START)
        phone.send(YpsoCharacteristic.TEMP_BASAL_START_STOP, YpsoCommands.startTempBasal(150, 30).ok())
        assertThat(phone.transport.state().tempBasal).isNull()
        assertThat(phone.transport.state().commands).isEqualTo(commands)
        phone.connect()
        phone.send(YpsoCharacteristic.TEMP_BASAL_START_STOP, YpsoCommands.startTempBasal(150, 30).ok())
        assertThat(phone.transport.state().tempBasal).isEqualTo(EmulatedTempBasal(null, 150))
        assertThat(phone.transport.state().commands).isEqualTo(commands + 1)
    }

    @Test
    fun `the state shows the pump's program, stop, reservoir and link`() = runTest {
        val phone = Phone(this)
        val state = phone.transport.state()
        assertThat(state.basal).isEqualTo(List(24) { 1.0 })
        assertThat(state.suspended).isFalse()
        assertThat(state.reservoir).isEqualTo(160.0)
        assertThat(state.linkUp).isFalse()
        assertThat(state.battery).isNull()
        phone.connect()
        assertThat(phone.transport.state().linkUp).isTrue()
        phone.transport.suspendOnPump(true)
        assertThat(phone.transport.state().suspended).isTrue()
    }

    @Test
    fun `a new pump in its place has a new identity and key, runs nothing and is not bonded`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.send(YpsoCharacteristic.TEMP_BASAL_START_STOP, YpsoCommands.startTempBasal(150, 30).ok())
        val serial = phone.pump.serial
        val key = phone.pump.key
        assertThat(phone.transport.replaceWithNewPump()).isTrue()
        assertThat(phone.pump.serial).isNotEqualTo(serial)
        assertThat(phone.pump.key).isNotEqualTo(key)
        assertThat(phone.transport.state().tempBasal).isNull()
        assertThat(phone.transport.connect(phone.pump.address)).isEqualTo(GattConnect.NotBonded)
    }

    @Test
    fun `a saved pump comes back with its counters, ring, selector, temporary basal, extended bolus and the bolus it gives`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.send(YpsoCharacteristic.TEMP_BASAL_START_STOP, YpsoCommands.startTempBasal(150, 30).ok())
        phone.send(YpsoCharacteristic.EVENT_INDEX, YpsoCommands.selectEvent(2).ok())
        phone.send(YpsoCharacteristic.BOLUS_START_STOP, YpsoCommands.standardBolus(500).ok())
        val sequence = phone.bolusStatus().fast.sequence
        val readCounter = phone.lastTail!!.counter
        val rows = phone.rowsWritten()
        val saved = phone.transport.saveState()
        phone.transport.breakLink()

        val next = Phone(this, restored = saved).apply {
            reboot = phone.reboot
            counter = phone.counter
        }
        next.connect()
        val status = next.bolusStatus()
        assertThat(next.lastTail).isEqualTo(CounterTail(phone.reboot, readCounter + 1))
        assertThat(status.fast.state).isEqualTo(BolusState.DELIVERING)
        assertThat(status.fast.sequence).isEqualTo(sequence)
        assertThat(next.transport.state().tempBasal).isEqualTo(EmulatedTempBasal(null, 150))
        assertThat(next.pump.inspect { eventIndex to nextSequence }).isEqualTo(2 to rows)
        delay(10_000)
        assertThat(next.transport.state().boluses).containsExactly(5.0)
        val reused = next.send(YpsoCharacteristic.EVENT_INDEX, YpsoCommands.selectEvent(0).ok(), counter = phone.counter - 1)
        assertThat(reused.code).isEqualTo(139)
    }

    @Test
    fun `a saved extended bolus runs on after the restore`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.send(YpsoCharacteristic.BOLUS_START_STOP, YpsoCommands.extendedBolus(200, 60).ok())
        val restored = YpsoPumpEmulator.restore(phone.transport.saveState(), clock = { phone.now() }, zone = ZoneOffset.UTC)
        assertThat(restored.state(linkUp = false).extendedBolus).isNotNull()
        delay(61 * 60_000L)
        assertThat(restored.state(linkUp = false).extendedBolus).isNull()
    }

    @Test
    fun `speed changes how fast a bolus runs, not the clock`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.transport.speed = EmulatorSpeed.FAST
        phone.bolus(100)
        delay(600)
        assertThat(phone.transport.state().bolusRunning).isFalse()
        phone.transport.speed = EmulatorSpeed.REAL
        phone.bolus(100)
        delay(600)
        assertThat(phone.transport.state().bolusRunning).isTrue()
    }

    @Test
    fun `a stop whose answer is lost still stops the bolus`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.bolus(500)
        phone.transport.loseAnswer(EmulatedCommand.BOLUS_STOP)
        assertThat(phone.send(YpsoCharacteristic.BOLUS_START_STOP, YpsoCommands.cancelBolus(BolusBlock.FAST))).isInstanceOf(MessageWrite.UnknownOutcome::class.java)
        assertThat(phone.transport.state().bolusRunning).isFalse()
        assertThat(phone.transport.state().boluses.single()).isLessThan(5.0)
    }

    @Test
    fun `a bolus sent again under the counter of one whose answer was lost is refused, so it is given once`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.transport.loseAnswer(EmulatedCommand.BOLUS_START)
        val counter = phone.counter
        phone.bolus(100)
        phone.connect()
        val again = phone.send(YpsoCharacteristic.BOLUS_START_STOP, YpsoCommands.standardBolus(100).ok(), counter = counter)
        assertThat(again.code).isEqualTo(139)
        delay(5_000)
        assertThat(phone.transport.state().boluses).containsExactly(1.0)
    }

    @Test
    fun `a pump saved between the end of a bolus and its end notification still sends it`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.listen()
        phone.bolus(100)
        delay(2_100)
        assertThat(phone.notifications).hasSize(1)
        assertThat(phone.transport.state().bolusRunning).isFalse()
        val saved = phone.transport.saveState()
        phone.transport.breakLink()

        val next = Phone(this, restored = saved)
        next.connect()
        next.listen()
        delay(1_000)
        assertThat(next.notifications.map { YpsoStatus.decodeBolusNotification(it).ok().fastState }).containsExactly(NotifiedState.ENDED)
    }
}
