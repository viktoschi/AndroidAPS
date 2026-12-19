package app.aaps.pump.ypsopump.emulator

import app.aaps.pump.ypsopump.protocol.CounterTail
import app.aaps.pump.ypsopump.protocol.HistoryEvent
import app.aaps.pump.ypsopump.protocol.PumpMode
import app.aaps.pump.ypsopump.protocol.Reservoir
import app.aaps.pump.ypsopump.protocol.YpsoAccessPassword
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic
import app.aaps.pump.ypsopump.protocol.YpsoCommands
import app.aaps.pump.ypsopump.protocol.YpsoDecoding
import app.aaps.pump.ypsopump.protocol.YpsoEnvelope
import app.aaps.pump.ypsopump.protocol.YpsoFraming
import app.aaps.pump.ypsopump.protocol.YpsoHistory
import app.aaps.pump.ypsopump.protocol.YpsoReadStatus
import app.aaps.pump.ypsopump.protocol.YpsoSettings
import app.aaps.pump.ypsopump.protocol.YpsoVersions
import app.aaps.pump.ypsopump.protocol.YpsoWriteStatus
import app.aaps.pump.ypsopump.protocol.ble.GattConnect
import app.aaps.pump.ypsopump.protocol.ble.GattLink
import app.aaps.pump.ypsopump.protocol.ble.GattRead
import app.aaps.pump.ypsopump.protocol.ble.GattStep
import app.aaps.pump.ypsopump.protocol.ble.GattWrite
import app.aaps.pump.ypsopump.protocol.ble.MessageRead
import app.aaps.pump.ypsopump.protocol.ble.MessageWrite
import app.aaps.pump.ypsopump.protocol.ble.readMessage
import app.aaps.pump.ypsopump.protocol.ble.writeAccessPassword
import app.aaps.pump.ypsopump.protocol.ble.writeMessage
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.time.ZoneOffset
import kotlin.random.Random

class YpsoPumpLinkTest {

    @Test
    fun `the pump has a serial and address in the pump's format, its own for each pump`() = runTest {
        val first = Phone(this, seed = 1).pump
        val second = Phone(this, seed = 2).pump
        for (pump in listOf(first, second)) {
            assertThat(pump.serial).matches("10[0-9]{6}")
            val offset = pump.serial.toInt() - 10_000_000
            assertThat(pump.address).isEqualTo("EC:2A:F0:%02X:%02X:%02X".format(offset shr 16, (offset shr 8) and 0xFF, offset and 0xFF))
            assertThat(pump.name).isEqualTo("YpsoPump_${pump.serial}")
        }
        assertThat(first.serial).isNotEqualTo(second.serial)
        assertThat(first.key).isNotEqualTo(second.key)
    }

    @Test
    fun `a phone without a bond cannot connect`() = runTest {
        val phone = Phone(this)
        assertThat(phone.transport.connect(phone.pump.address)).isEqualTo(GattConnect.NotBonded)
        phone.transport.adapter.createBond(phone.pump.address)
        assertThat(phone.transport.connect(phone.pump.address)).isInstanceOf(GattConnect.Ready::class.java)
        assertThat(phone.transport.connect(phone.pump.address)).isEqualTo(GattConnect.AlreadyOpen)
    }

    @Test
    fun `nothing is read or written before the access password, and a wrong password opens nothing`() = runTest {
        val phone = Phone(this)
        phone.transport.adapter.createBond(phone.pump.address)
        phone.transport.connect(phone.pump.address)
        assertThat(phone.transport.readMessage(YpsoCharacteristic.SYSTEM_STATUS)).isInstanceOf(MessageRead.UnknownOutcome::class.java)
        assertThat(phone.transport.read(YpsoCharacteristic.MASTER_SOFTWARE_VERSION)).isInstanceOf(GattRead.Status::class.java)

        val wrong = YpsoAccessPassword.forAddress("00:11:22:33:44:55").ok()
        phone.transport.write(YpsoCharacteristic.ACCESS_PASSWORD, wrong)
        assertThat(phone.transport.readMessage(YpsoCharacteristic.SYSTEM_STATUS)).isInstanceOf(MessageRead.UnknownOutcome::class.java)
        assertThat(phone.send(YpsoCharacteristic.EVENT_INDEX, YpsoCommands.selectEvent(2).ok()).code).isEqualTo(YpsoPumpEmulator.UNNAMED_REFUSAL)

        phone.transport.write(YpsoCharacteristic.ACCESS_PASSWORD, YpsoAccessPassword.forAddress(phone.pump.address).ok())
        assertThat(phone.systemStatus().mode).isEqualTo(PumpMode.RUNNING)
    }

    @Test
    fun `the password is asked again on every link`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.transport.gatt.close()
        phone.transport.connect(phone.pump.address)
        assertThat(phone.transport.readMessage(YpsoCharacteristic.SYSTEM_STATUS)).isInstanceOf(MessageRead.UnknownOutcome::class.java)
    }

    @Test
    fun `version strings are plain ASCII with one NUL`() = runTest {
        val phone = Phone(this)
        phone.connect()
        val master = (phone.transport.read(YpsoCharacteristic.MASTER_SOFTWARE_VERSION) as GattRead.Value).bytes
        assertThat(String(master, Charsets.US_ASCII)).isEqualTo("V05.00.52\u0000")
        assertThat(YpsoVersions.decodeFirmware(master).ok().major).isEqualTo(5)
        val control = (phone.transport.read(YpsoCharacteristic.CONTROL_SERVICE_VERSION) as GattRead.Value).bytes
        assertThat(String(control, Charsets.US_ASCII)).isEqualTo("1.3\u0000")
    }

    @Test
    fun `a status read is 4 frames, a bolus status 6, a selector write 4 with a last frame of 4 bytes`() = runTest {
        val phone = Phone(this)
        phone.connect()
        val first = (phone.transport.read(YpsoCharacteristic.SYSTEM_STATUS) as GattRead.Value).bytes
        assertThat(first[0].toInt() and 0x0F).isEqualTo(4)
        val bolus = (phone.transport.read(YpsoCharacteristic.BOLUS_STATUS) as GattRead.Value).bytes
        assertThat(bolus[0].toInt() and 0x0F).isEqualTo(6)
        val selector = YpsoEnvelope.seal(phone.key, YpsoCommands.selectEvent(0).ok(), CounterTail(phone.reboot, phone.counter)).ok()
        val frames = YpsoFraming.split(selector).ok()
        assertThat(frames).hasSize(4)
        assertThat(frames.last().size).isEqualTo(4)
    }

    @Test
    fun `the captured status of a stopped pump comes out byte for byte`() = runTest {
        val phone = Phone(this)
        phone.pump.suspendOnPump(true)
        phone.pump.configure {
            reservoir = 4099.0
            batteryBars = 2
        }
        phone.connect()
        assertThat(phone.read(YpsoCharacteristic.SYSTEM_STATUS).toHex()).isEqualTo("030310000002000000006400000000000000a4ec")
    }

    @Test
    fun `the read counter rises by one with each encrypted response, across links, under the pump's reboot counter`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.read(YpsoCharacteristic.SYSTEM_STATUS)
        val first = phone.lastTail!!
        assertThat(first.reboot).isEqualTo(phone.reboot)
        phone.read(YpsoCharacteristic.SYSTEM_DATE)
        assertThat(phone.lastTail!!.counter).isEqualTo(first.counter + 1)
        phone.transport.gatt.close()
        phone.connect()
        phone.read(YpsoCharacteristic.BOLUS_STATUS)
        assertThat(phone.lastTail!!.counter).isEqualTo(first.counter + 2)
    }

    @Test
    fun `a write counter above the last accepted is taken, however far above`() = runTest {
        val phone = Phone(this)
        phone.connect()
        assertThat(phone.send(YpsoCharacteristic.EVENT_INDEX, YpsoCommands.selectEvent(1).ok()).code).isEqualTo(0)
        phone.counter += 1_000_000_000_000L
        assertThat(phone.send(YpsoCharacteristic.EVENT_INDEX, YpsoCommands.selectEvent(2).ok()).code).isEqualTo(0)
        assertThat(YpsoSettings.decodeValue(phone.read(YpsoCharacteristic.EVENT_INDEX)).ok()).isEqualTo(2)
    }

    @Test
    fun `a write counter equal to or below the last accepted gets 139 and the write is not carried out`() = runTest {
        val phone = Phone(this)
        phone.connect()
        val accepted = phone.counter
        phone.send(YpsoCharacteristic.EVENT_INDEX, YpsoCommands.selectEvent(1).ok())

        val equal = phone.send(YpsoCharacteristic.EVENT_INDEX, YpsoCommands.selectEvent(2).ok(), counter = accepted)
        assertThat(equal).isEqualTo(MessageWrite.FinalFrameStatus(YpsoWriteStatus.COUNTER_BELOW_FLOOR))
        val below = phone.send(YpsoCharacteristic.EVENT_INDEX, YpsoCommands.selectEvent(3).ok(), counter = accepted - 1)
        assertThat(below).isEqualTo(MessageWrite.FinalFrameStatus(YpsoWriteStatus.COUNTER_BELOW_FLOOR))
        assertThat(YpsoSettings.decodeValue(phone.read(YpsoCharacteristic.EVENT_INDEX)).ok()).isEqualTo(1)

        assertThat(phone.send(YpsoCharacteristic.EVENT_INDEX, YpsoCommands.selectEvent(4).ok(), counter = accepted + 1).code).isEqualTo(0)
        assertThat(YpsoSettings.decodeValue(phone.read(YpsoCharacteristic.EVENT_INDEX)).ok()).isEqualTo(4)
    }

    @Test
    fun `a refused command uses up its counter`() = runTest {
        val phone = Phone(this)
        phone.connect()
        val used = phone.counter
        assertThat(phone.send(YpsoCharacteristic.TEMP_BASAL_START_STOP, YpsoCommands.startTempBasal(150, 30).ok()).code).isEqualTo(0)
        assertThat(phone.send(YpsoCharacteristic.TEMP_BASAL_START_STOP, YpsoCommands.startTempBasal(50, 30).ok()).code).isEqualTo(134)
        val reused = phone.send(YpsoCharacteristic.TEMP_BASAL_START_STOP, YpsoCommands.stopTempBasal(), counter = used + 1)
        assertThat(reused).isEqualTo(MessageWrite.FinalFrameStatus(YpsoWriteStatus.COUNTER_BELOW_FLOOR))
        delay(1_000)
        assertThat(phone.systemStatus().tempBasalPercent).isEqualTo(150)
    }

    @Test
    fun `a write under another key or with a flipped tag gets 138 and changes nothing`() = runTest {
        val phone = Phone(this)
        phone.connect()
        val ownKey = phone.key
        phone.key = ByteArray(32) { 0x5A }
        assertThat(phone.send(YpsoCharacteristic.EVENT_INDEX, YpsoCommands.selectEvent(5).ok()).code).isEqualTo(138)

        phone.key = ownKey
        val sealed = YpsoEnvelope.seal(ownKey, YpsoCommands.selectEvent(6).ok(), CounterTail(phone.reboot, phone.counter++)).ok()
        sealed[sealed.size - YpsoEnvelope.NONCE_SIZE - 1] = (sealed[sealed.size - YpsoEnvelope.NONCE_SIZE - 1].toInt() xor 1).toByte()
        assertThat(phone.transport.writeMessage(YpsoCharacteristic.EVENT_INDEX, sealed).code).isEqualTo(138)

        assertThat(YpsoSettings.decodeValue(phone.read(YpsoCharacteristic.EVENT_INDEX)).ok()).isEqualTo(0)
    }

    @Test
    fun `a phone with another key cannot open what the pump answers`() = runTest {
        val phone = Phone(this)
        phone.connect()
        val read = phone.transport.readMessage(YpsoCharacteristic.SYSTEM_STATUS) as MessageRead.Received
        assertThat(YpsoEnvelope.open(ByteArray(32) { 0x5A }, read.message)).isEqualTo(YpsoDecoding.NotAuthentic)
    }

    @Test
    fun `after a key exchange by another app the pump answers under the new key and refuses the old one`() = runTest {
        val phone = Phone(this)
        phone.connect()
        val oldKey = phone.key
        val newKey = phone.pump.exchangeKey()
        val read = phone.transport.readMessage(YpsoCharacteristic.SYSTEM_STATUS) as MessageRead.Received
        assertThat(YpsoEnvelope.open(oldKey, read.message)).isEqualTo(YpsoDecoding.NotAuthentic)
        assertThat(YpsoEnvelope.open(newKey, read.message)).isInstanceOf(YpsoDecoding.Ok::class.java)
        assertThat(phone.send(YpsoCharacteristic.EVENT_INDEX, YpsoCommands.selectEvent(1).ok()).code).isEqualTo(138)
    }

    @Test
    fun `a key the pump no longer accepts gets 140 on a read`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.pump.expireKey()
        assertThat(phone.transport.readMessage(YpsoCharacteristic.SYSTEM_STATUS))
            .isEqualTo(MessageRead.ReadStatus(1, YpsoReadStatus.KEY_NOT_ACCEPTED))
    }

    @Test
    fun `a reboot raises the reboot counter, restarts the read counter at 1 and resets the write counter`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.counter += 5_000
        assertThat(phone.send(YpsoCharacteristic.EVENT_INDEX, YpsoCommands.selectEvent(1).ok()).code).isEqualTo(0)
        val before = phone.reboot
        phone.transport.reboot()
        phone.connect()
        phone.read(YpsoCharacteristic.SYSTEM_STATUS)
        assertThat(phone.lastTail).isEqualTo(CounterTail(before + 1, 1))

        val stale = phone.send(YpsoCharacteristic.EVENT_INDEX, YpsoCommands.selectEvent(2).ok(), counter = 1, reboot = before)
        assertThat(stale.code).isNotEqualTo(0)
        phone.reboot = before + 1
        assertThat(phone.send(YpsoCharacteristic.EVENT_INDEX, YpsoCommands.selectEvent(3).ok(), counter = 1).code).isEqualTo(0)
        assertThat(YpsoSettings.decodeValue(phone.read(YpsoCharacteristic.EVENT_INDEX)).ok()).isEqualTo(3)
    }

    @Test
    fun `after a reboot the pump does not know its level, stays in Stop and keeps history and sequence`() = runTest {
        val phone = Phone(this)
        phone.connect()
        val newest = phone.newestRow()
        phone.transport.reboot()
        phone.reboot++
        phone.connect()
        assertThat(phone.read(YpsoCharacteristic.SYSTEM_STATUS).toHex()).isEqualTo("03ffffffff0300000000640000000000000076be")
        val status = phone.systemStatus()
        assertThat(status.reservoir).isEqualTo(Reservoir.Unknown)
        val rows = phone.rows(2)
        assertThat(rows[1].sequence).isEqualTo(newest.sequence)
        assertThat(rows[0].sequence).isEqualTo(newest.sequence + 1)
        assertThat(phone.pump.suspendOnPump(false)).isFalse()
    }

    @Test
    fun `after a rewind and priming the pump knows its level again and can run`() = runTest {
        val phone = Phone(this)
        phone.transport.reboot()
        phone.reboot++
        assertThat(phone.pump.changeCartridge(150.0)).isTrue()
        phone.connect()
        val (priming, rewind) = phone.rows(2)
        assertThat(YpsoHistory.classify(rewind).ok()).isEqualTo(HistoryEvent.RewindFinished)
        assertThat(YpsoHistory.classify(priming).ok()).isEqualTo(HistoryEvent.PrimingFinished)
        assertThat(phone.systemStatus().reservoir).isEqualTo(Reservoir.Level(15_000))
        assertThat(phone.pump.suspendOnPump(false)).isTrue()
        assertThat(phone.pump.changeCartridge(150.0)).isFalse()
    }

    @Test
    fun `interleaved multi-frame reads take each other's frames`() = runTest {
        val phone = Phone(this)
        phone.connect()
        val status = phone.transport.read(YpsoCharacteristic.SYSTEM_STATUS) as GattRead.Value
        val bolus = phone.transport.read(YpsoCharacteristic.BOLUS_STATUS) as GattRead.Value
        val continued = List(3) { (phone.transport.read(YpsoCharacteristic.EXTENDED_READ) as GattRead.Value).bytes }
        assertThat(YpsoFraming.reassemble(listOf(status.bytes) + continued)).isInstanceOf(YpsoDecoding.Failure::class.java)
        assertThat(continued.map { it[0].toInt() and 0xFF }).containsExactly(0x26, 0x36, 0x46).inOrder()
        assertThat(bolus.bytes[0].toInt() and 0xFF).isEqualTo(0x16)
    }

    @Test
    fun `the continuation register is pump state that outlives a link`() = runTest {
        val phone = Phone(this)
        phone.connect()
        val first = phone.transport.read(YpsoCharacteristic.SYSTEM_STATUS) as GattRead.Value
        phone.transport.gatt.close()
        phone.connect()
        val rest = List(3) { (phone.transport.read(YpsoCharacteristic.EXTENDED_READ) as GattRead.Value).bytes }
        val message = YpsoFraming.reassemble(listOf(first.bytes) + rest).ok()
        assertThat(YpsoEnvelope.open(phone.key, message)).isInstanceOf(YpsoDecoding.Ok::class.java)
        assertThat(phone.transport.read(YpsoCharacteristic.EXTENDED_READ)).isInstanceOf(GattRead.Status::class.java)
    }

    @Test
    fun `an earlier frame of a write is answered 0 and only the final frame carries the result`() = runTest {
        val phone = Phone(this)
        phone.connect()
        val sealed = YpsoEnvelope.seal(phone.key, YpsoCommands.startTempBasal(150, 30).ok(), CounterTail(phone.reboot, phone.counter++)).ok()
        val frames = YpsoFraming.split(sealed).ok()
        frames.dropLast(1).forEach { assertThat(phone.transport.write(YpsoCharacteristic.TEMP_BASAL_START_STOP, it)).isEqualTo(GattWrite.Success) }
        assertThat(phone.systemStatus().tempBasalPercent).isEqualTo(100)
        assertThat(phone.transport.write(YpsoCharacteristic.TEMP_BASAL_START_STOP, frames.last())).isEqualTo(GattWrite.Success)
    }

    @Test
    fun `a frame out of order ends the write without carrying it out`() = runTest {
        val phone = Phone(this)
        phone.connect()
        val sealed = YpsoEnvelope.seal(phone.key, YpsoCommands.selectEvent(2).ok(), CounterTail(phone.reboot, phone.counter++)).ok()
        val frames = YpsoFraming.split(sealed).ok()
        phone.transport.write(YpsoCharacteristic.EVENT_INDEX, frames[0])
        assertThat(phone.transport.write(YpsoCharacteristic.EVENT_INDEX, frames[2])).isInstanceOf(GattWrite.Status::class.java)
        phone.transport.write(YpsoCharacteristic.EVENT_INDEX, frames[3])
        assertThat(YpsoSettings.decodeValue(phone.read(YpsoCharacteristic.EVENT_INDEX)).ok()).isEqualTo(0)
    }

    @Test
    fun `a pump out of range lets an operation time out, abandons the link and never connects`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.transport.setOutOfRange(true)
        assertThat(phone.transport.read(YpsoCharacteristic.SYSTEM_STATUS)).isEqualTo(GattRead.NoCallback)
        assertThat(phone.transport.link.value).isEqualTo(GattLink.Abandoned)
        assertThat(phone.transport.connect(phone.pump.address)).isEqualTo(GattConnect.NoCallback(GattStep.CONNECTION))
        phone.transport.setOutOfRange(false)
        phone.connect()
    }

    @Test
    fun `a broken link drops and the next connect works`() = runTest {
        val phone = Phone(this)
        phone.connect()
        assertThat(phone.transport.breakLink()).isTrue()
        assertThat(phone.transport.link.value).isInstanceOf(GattLink.Dropped::class.java)
        assertThat(phone.transport.read(YpsoCharacteristic.SYSTEM_STATUS)).isEqualTo(GattRead.NoCallback)
        phone.connect()
        assertThat(phone.systemStatus().mode).isEqualTo(PumpMode.RUNNING)
    }

    @Test
    fun `notifications cannot be enabled before the access password`() = runTest {
        val phone = Phone(this)
        phone.transport.adapter.createBond(phone.pump.address)
        phone.transport.connect(phone.pump.address)
        assertThat(phone.transport.enableNotifications(YpsoCharacteristic.BOLUS_NOTIFICATION))
            .isEqualTo(GattWrite.Status(YpsoPumpEmulator.UNNAMED_REFUSAL))
        assertThat(phone.transport.writeAccessPassword(phone.pump.address).ok()).isEqualTo(GattWrite.Success)
        val received = mutableListOf<ByteArray>()
        backgroundScope.launch { phone.transport.notifications(YpsoCharacteristic.BOLUS_NOTIFICATION).collect { received += it } }
        assertThat(phone.send(YpsoCharacteristic.BOLUS_START_STOP, YpsoCommands.standardBolus(100).ok())).isEqualTo(MessageWrite.Accepted)
        delay(3_000)
        assertThat(received).isEmpty()
    }

    @Test
    fun `a key the pump no longer accepts gets 140 on a write, which is not carried out`() = runTest {
        val phone = Phone(this)
        phone.connect()
        phone.pump.expireKey()
        assertThat(phone.send(YpsoCharacteristic.EVENT_INDEX, YpsoCommands.selectEvent(2).ok()).code).isEqualTo(YpsoReadStatus.KEY_NOT_ACCEPTED.code)
        assertThat(phone.pump.inspect { eventIndex }).isEqualTo(0)
    }

    @Test
    fun `a short frame before the last ends the write with 141 and nothing is carried out`() = runTest {
        val phone = Phone(this)
        phone.connect()
        val sealed = YpsoEnvelope.seal(phone.key, YpsoCommands.selectEvent(2).ok(), CounterTail(phone.reboot, phone.counter++)).ok()
        val frames = YpsoFraming.split(sealed).ok()
        assertThat(phone.transport.write(YpsoCharacteristic.EVENT_INDEX, frames[0].copyOf(10))).isEqualTo(GattWrite.Status(141))
        frames.drop(1).forEach { phone.transport.write(YpsoCharacteristic.EVENT_INDEX, it) }
        assertThat(phone.pump.inspect { eventIndex }).isEqualTo(0)
    }

    @Test
    fun `a reboot clears the continuation register`() = runTest {
        val phone = Phone(this)
        phone.connect()
        assertThat(phone.transport.read(YpsoCharacteristic.SYSTEM_STATUS)).isInstanceOf(GattRead.Value::class.java)
        phone.transport.reboot()
        phone.reboot++
        phone.connect()
        assertThat(phone.transport.read(YpsoCharacteristic.EXTENDED_READ)).isEqualTo(GattRead.Status(YpsoPumpEmulator.UNNAMED_REFUSAL))
    }

    @Test
    fun `each frame of a write reads the pump clock once`() = runTest {
        var reads = 0
        val pump = YpsoPumpEmulator(clock = { reads++; PHONE_START }, zone = ZoneOffset.UTC, random = Random(7))
        pump.linkUp()
        pump.write(YpsoCharacteristic.ACCESS_PASSWORD, YpsoAccessPassword.forAddress(pump.address).ok()) { null }
        val tail = pump.inspect { CounterTail(rebootCounter, writeCounter + 1) }
        val frames = YpsoFraming.split(YpsoEnvelope.seal(pump.key, YpsoCommands.startTempBasal(150, 30).ok(), tail).ok()).ok()
        val clockReads = frames.map { frame ->
            reads = 0
            pump.write(YpsoCharacteristic.TEMP_BASAL_START_STOP, frame) { null }
            reads
        }
        assertThat(clockReads).containsExactlyElementsIn(List(frames.size) { 1 })
        assertThat(pump.state(linkUp = true).tempBasal).isNotNull()
    }
}
