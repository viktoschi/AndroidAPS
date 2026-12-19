package app.aaps.pump.ypsopump.link

import app.aaps.pump.ypsopump.Rig
import app.aaps.pump.ypsopump.WireLog
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic
import app.aaps.pump.ypsopump.protocol.CounterTail
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.BOLUS_START_STOP
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.EVENT_INDEX
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.TEMP_BASAL_START_STOP
import app.aaps.pump.ypsopump.protocol.YpsoCommands
import app.aaps.pump.ypsopump.protocol.YpsoEncoding
import app.aaps.pump.ypsopump.protocol.YpsoEnvelope
import app.aaps.pump.ypsopump.protocol.YpsoFraming
import app.aaps.pump.ypsopump.protocol.YpsoWriteStatus
import app.aaps.pump.ypsopump.protocol.ble.GattRead
import app.aaps.pump.ypsopump.protocol.ble.GattWrite
import app.aaps.pump.ypsopump.protocol.ble.YpsoBleTransport
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.random.Random

class YpsoLinkWriteTest {

    private val tempBasal = (YpsoCommands.startTempBasal(150, 30) as YpsoEncoding.Ok).value
    private val bolus = (YpsoCommands.standardBolus(100) as YpsoEncoding.Ok).value

    private class Wired(val rig: Rig, val wire: WireLog)

    /** Paired, one selector write accepted, then a new link: the pump's floor is the session's counter. */
    private suspend fun TestScope.wired(): Wired {
        val rig = Rig(this, wrap = ::WireLog)
        rig.pair()
        assertThat(rig.link.write(EVENT_INDEX, Rig.SELECT_NEWEST)).isEqualTo(EncryptedWrite.Accepted)
        rig.open()
        return Wired(rig, rig.transport as WireLog).also { it.wire.clear() }
    }

    private fun Rig.tempBasalPercent(): Int? = emulator.state().tempBasal?.percent

    @Test
    fun `a command write as the first write of a link goes out once, after the gate's selector write`() = runTest {
        val (rig, wire) = wired().let { it.rig to it.wire }
        val ours = rig.store.session!!.writeCounter

        assertThat(rig.link.write(TEMP_BASAL_START_STOP, tempBasal)).isEqualTo(EncryptedWrite.Accepted)

        assertThat(wire.characteristics).containsExactly(EVENT_INDEX, TEMP_BASAL_START_STOP).inOrder()
        assertThat(wire.counters).containsExactly(ours + 1, ours + 2).inOrder()
        assertThat(rig.tempBasalPercent()).isEqualTo(150)
        wire.clear()
        assertThat(rig.link.write(TEMP_BASAL_START_STOP, YpsoCommands.stopTempBasal())).isEqualTo(EncryptedWrite.Accepted)
        assertThat(wire.characteristics).containsExactly(TEMP_BASAL_START_STOP)
    }

    @Test
    fun `a clock write is a command write and is gated`() = runTest {
        val (rig, wire) = wired().let { it.rig to it.wire }

        rig.link.write(YpsoCharacteristic.SYSTEM_TIME, byteArrayOf(6, 0, 0))

        assertThat(wire.characteristics).containsExactly(EVENT_INDEX, YpsoCharacteristic.SYSTEM_TIME).inOrder()
    }

    @Test
    fun `a write to any selector refused with 139 is sent again, and a command write is not`() = runTest {
        val selectors = listOf(EVENT_INDEX, YpsoCharacteristic.ALARM_INDEX, YpsoCharacteristic.SYSTEM_HISTORY_INDEX, YpsoCharacteristic.SETTING_ID)
        for (characteristic in selectors + TEMP_BASAL_START_STOP) {
            val (rig, wire) = wired().let { it.rig to it.wire }
            assertThat(rig.link.write(EVENT_INDEX, Rig.SELECT_NEWEST)).isEqualTo(EncryptedWrite.Accepted)
            wire.clear()
            wire.answer = { if (wire.sends.size == 1) GattWrite.Status(YpsoWriteStatus.COUNTER_BELOW_FLOOR.code) else null }

            val result = rig.link.write(characteristic, if (characteristic == TEMP_BASAL_START_STOP) tempBasal else Rig.SELECT_NEWEST)

            if (characteristic in selectors) {
                assertThat(wire.characteristics).containsExactly(characteristic, characteristic)
                assertThat(result).isNotInstanceOf(EncryptedWrite.Unknown::class.java)
            } else {
                assertThat(wire.characteristics).containsExactly(characteristic)
                assertThat(result).isInstanceOf(EncryptedWrite.Unknown::class.java)
            }
        }
    }

    @Test
    fun `with the floor raised, the search happens on the gate and the command goes out once`() = runTest {
        val (rig, wire) = wired().let { it.rig to it.wire }
        val ours = rig.store.session!!.writeCounter
        rig.otherHolderSelects(ours + 1_000, rig.store.session!!.rebootCounter)
        rig.open()

        assertThat(rig.link.write(TEMP_BASAL_START_STOP, tempBasal)).isEqualTo(EncryptedWrite.Accepted)

        assertThat(wire.characteristics.dropLast(1).toSet()).containsExactly(EVENT_INDEX)
        assertThat(wire.characteristics.count { it == TEMP_BASAL_START_STOP }).isEqualTo(1)
        assertThat(wire.characteristics.last()).isEqualTo(TEMP_BASAL_START_STOP)
        assertThat(wire.sends.size).isGreaterThan(2)
        assertThat(wire.counters.last()).isEqualTo(wire.counters[wire.counters.size - 2] + 1)
        assertThat(rig.tempBasalPercent()).isEqualTo(150)
        wire.assertNoCounterRepeated()
    }

    @Test
    fun `a gate that ends with another code, an unknown outcome or 32 refusals sends no command`() = runTest {
        val endings = listOf(
            GattWrite.Status(YpsoWriteStatus.VALUE_INVALID.code) to EncryptedWrite.GateNotPassed(EncryptedWrite.Refused(YpsoWriteStatus.VALUE_INVALID)),
            GattWrite.Status(UNLISTED_STATUS) to null,
            GattWrite.Status(YpsoWriteStatus.COUNTER_BELOW_FLOOR.code) to EncryptedWrite.GateNotPassed(EncryptedWrite.FloorNotFound)
        )
        for ((answer, expected) in endings) {
            val (rig, wire) = wired().let { it.rig to it.wire }
            wire.answer = { if (it.characteristic == EVENT_INDEX) answer else null }

            val result = rig.link.write(TEMP_BASAL_START_STOP, tempBasal)

            if (expected != null) assertThat(result).isEqualTo(expected)
            else assertThat((result as EncryptedWrite.GateNotPassed).gate).isInstanceOf(EncryptedWrite.Unknown::class.java)
            assertThat(wire.characteristics).doesNotContain(TEMP_BASAL_START_STOP)
            assertThat(rig.tempBasalPercent()).isNull()
        }
    }

    @Test
    fun `a gate whose counter cannot be stored sends nothing`() = runTest {
        val (rig, wire) = wired().let { it.rig to it.wire }
        assertThat(rig.link.readStatus()).isInstanceOf(StatusRead.Read::class.java)
        rig.store.failing = true

        val result = rig.link.write(TEMP_BASAL_START_STOP, tempBasal)

        assertThat((result as EncryptedWrite.GateNotPassed).gate).isInstanceOf(EncryptedWrite.NotSent::class.java)
        assertThat(wire.sends).isEmpty()
        assertThat(rig.tempBasalPercent()).isNull()
    }

    @Test
    fun `a 139 on a command write after an accepted write is not sent again and reads as unknown`() = runTest {
        val (rig, wire) = wired().let { it.rig to it.wire }
        assertThat(rig.link.write(EVENT_INDEX, Rig.SELECT_NEWEST)).isEqualTo(EncryptedWrite.Accepted)
        wire.clear()
        wire.answer = { if (it.characteristic == TEMP_BASAL_START_STOP) GattWrite.Status(YpsoWriteStatus.COUNTER_BELOW_FLOOR.code) else null }

        assertThat(rig.link.write(TEMP_BASAL_START_STOP, tempBasal)).isInstanceOf(EncryptedWrite.Unknown::class.java)

        assertThat(wire.characteristics).containsExactly(TEMP_BASAL_START_STOP)
        assertThat(rig.link.isReady).isFalse()
        wire.answer = null
        rig.open()
        wire.clear()
        assertThat(rig.link.write(TEMP_BASAL_START_STOP, tempBasal)).isEqualTo(EncryptedWrite.Accepted)
        assertThat(wire.characteristics).containsExactly(EVENT_INDEX, TEMP_BASAL_START_STOP).inOrder()
        wire.assertNoCounterRepeated()
    }

    @Test
    fun `a refusal with another code does not verify the floor`() = runTest {
        val (rig, wire) = wired().let { it.rig to it.wire }
        var refuse = true
        wire.answer = { if (refuse && it.characteristic == EVENT_INDEX) GattWrite.Status(YpsoWriteStatus.VALUE_INVALID.code) else null }
        assertThat(rig.link.write(EVENT_INDEX, Rig.SELECT_NEWEST)).isEqualTo(EncryptedWrite.Refused(YpsoWriteStatus.VALUE_INVALID))
        refuse = false
        wire.clear()

        assertThat(rig.link.write(TEMP_BASAL_START_STOP, tempBasal)).isEqualTo(EncryptedWrite.Accepted)

        assertThat(wire.characteristics).containsExactly(EVENT_INDEX, TEMP_BASAL_START_STOP).inOrder()
    }

    @Test
    fun `a pump restart found before the first write of a link stops a command write and lets a selector write go`() = runTest {
        val (rig, wire) = wired().let { it.rig to it.wire }
        val reboot = rig.session.rebootCounter!!
        rig.emulator.reboot()
        rig.open()

        assertThat(rig.link.write(TEMP_BASAL_START_STOP, tempBasal)).isEqualTo(EncryptedWrite.PumpRestarted)

        assertThat(wire.sends).isEmpty()
        assertThat(rig.tempBasalPercent()).isNull()
        assertThat(rig.session.rebootCounter).isEqualTo(reboot + 1)

        rig.emulator.reboot()
        rig.open()
        assertThat(rig.link.write(EVENT_INDEX, Rig.SELECT_NEWEST)).isEqualTo(EncryptedWrite.Accepted)
        assertThat(wire.characteristics).containsExactly(EVENT_INDEX)
        assertThat(rig.session.rebootCounter).isEqualTo(reboot + 2)
    }

    @Test
    fun `an unacknowledged restart refuses every later command write unsent, on this link and the next`() = runTest {
        val (rig, wire) = wired().let { it.rig to it.wire }
        rig.emulator.reboot()
        rig.open()

        assertThat(rig.link.write(TEMP_BASAL_START_STOP, tempBasal)).isEqualTo(EncryptedWrite.PumpRestarted)
        assertThat(rig.link.write(TEMP_BASAL_START_STOP, tempBasal)).isEqualTo(EncryptedWrite.PumpRestarted)
        rig.open()
        assertThat(rig.link.write(TEMP_BASAL_START_STOP, tempBasal)).isEqualTo(EncryptedWrite.PumpRestarted)

        assertThat(wire.characteristics).doesNotContain(TEMP_BASAL_START_STOP)
        assertThat(rig.tempBasalPercent()).isNull()
        assertThat(rig.store.session!!.restartSeen).isTrue()
    }

    @Test
    fun `a restart taken from a status whose body does not decode still refuses command writes`() = runTest {
        val served = ArrayDeque<GattRead>()
        val rig = Rig(this, wrap = { emulator ->
            val wire = WireLog(emulator)
            object : YpsoBleTransport by wire {
                override suspend fun read(characteristic: YpsoCharacteristic): GattRead = served.removeFirstOrNull() ?: wire.read(characteristic)
                override suspend fun write(characteristic: YpsoCharacteristic, value: ByteArray): GattWrite = wire.write(characteristic, value)
            }
        })
        rig.pair()
        val reboot = rig.session.rebootCounter!!
        rig.emulator.reboot()
        rig.open()
        val notAStatus = (YpsoEnvelope.seal(rig.pump.key, byteArrayOf(1, 2, 3), CounterTail(reboot + 1, 5)) as YpsoEncoding.Ok).value
        (YpsoFraming.split(notAStatus) as YpsoEncoding.Ok).value.forEach { served.addLast(GattRead.Value(it)) }
        val commands = rig.commands()

        assertThat(rig.link.write(TEMP_BASAL_START_STOP, tempBasal)).isEqualTo(EncryptedWrite.PumpRestarted)
        assertThat(rig.link.write(TEMP_BASAL_START_STOP, tempBasal)).isEqualTo(EncryptedWrite.PumpRestarted)

        assertThat(served).isEmpty()
        assertThat(rig.session.rebootCounter).isEqualTo(reboot + 1)
        assertThat(rig.commands()).isEqualTo(commands)
        assertThat(rig.tempBasalPercent()).isNull()
    }

    @Test
    fun `an unacknowledged restart survives an app restart`() = runTest {
        val (rig, wire) = wired().let { it.rig to it.wire }
        rig.emulator.reboot()
        rig.open()
        assertThat(rig.link.write(TEMP_BASAL_START_STOP, tempBasal)).isEqualTo(EncryptedWrite.PumpRestarted)

        rig.restart()
        rig.open()

        assertThat(rig.session.restartSeen).isTrue()
        assertThat(rig.link.write(TEMP_BASAL_START_STOP, tempBasal)).isEqualTo(EncryptedWrite.PumpRestarted)
        assertThat(wire.characteristics).doesNotContain(TEMP_BASAL_START_STOP)
    }

    @Test
    fun `a restart first seen by the caller's own status read or read refuses the next command write`() = runTest {
        for (seeing in listOf<suspend (Rig) -> Unit>({ it.link.readStatus() }, { it.link.read(YpsoCharacteristic.SYSTEM_STATUS) })) {
            val (rig, wire) = wired().let { it.rig to it.wire }
            rig.emulator.reboot()
            rig.open()
            seeing(rig)

            assertThat(rig.link.write(TEMP_BASAL_START_STOP, tempBasal)).isEqualTo(EncryptedWrite.PumpRestarted)

            assertThat(wire.characteristics).doesNotContain(TEMP_BASAL_START_STOP)
        }
    }

    @Test
    fun `an acknowledged restart lets a command write through the gate and out`() = runTest {
        val (rig, wire) = wired().let { it.rig to it.wire }
        rig.emulator.reboot()
        rig.open()
        assertThat(rig.link.write(TEMP_BASAL_START_STOP, tempBasal)).isEqualTo(EncryptedWrite.PumpRestarted)

        assertThat(rig.link.acknowledgeRestart(rig.session.rebootCounter!!)).isTrue()

        assertThat(rig.store.session!!.restartSeen).isFalse()
        assertThat(rig.link.write(TEMP_BASAL_START_STOP, tempBasal)).isNotEqualTo(EncryptedWrite.PumpRestarted)
        assertThat(wire.characteristics).containsExactly(EVENT_INDEX, TEMP_BASAL_START_STOP).inOrder()
    }

    @Test
    fun `an acknowledgement for an earlier restart leaves a later one unacknowledged`() = runTest {
        val (rig, wire) = wired().let { it.rig to it.wire }
        rig.emulator.reboot()
        rig.open()
        assertThat(rig.link.readStatus()).isInstanceOf(StatusRead.Read::class.java)
        val refreshedFor = rig.session.rebootCounter!!
        rig.emulator.reboot()
        rig.open()
        assertThat(rig.link.readStatus()).isInstanceOf(StatusRead.Read::class.java)
        assertThat(rig.session.rebootCounter).isEqualTo(refreshedFor + 1)

        assertThat(rig.link.acknowledgeRestart(refreshedFor)).isFalse()

        assertThat(rig.store.session!!.restartSeen).isTrue()
        assertThat(rig.link.write(TEMP_BASAL_START_STOP, tempBasal)).isEqualTo(EncryptedWrite.PumpRestarted)
        assertThat(wire.sends).isEmpty()
    }

    @Test
    fun `an acknowledgement that cannot be stored leaves command writes refused`() = runTest {
        val (rig, wire) = wired().let { it.rig to it.wire }
        rig.emulator.reboot()
        rig.open()
        assertThat(rig.link.readStatus()).isInstanceOf(StatusRead.Read::class.java)
        rig.store.failing = true

        assertThat(rig.link.acknowledgeRestart(rig.session.rebootCounter!!)).isFalse()

        rig.store.failing = false
        assertThat(rig.session.restartSeen).isTrue()
        assertThat(rig.link.write(TEMP_BASAL_START_STOP, tempBasal)).isEqualTo(EncryptedWrite.PumpRestarted)
        assertThat(wire.sends).isEmpty()
    }

    @Test
    fun `a key installed by any path un-verifies the floor`() = runTest {
        val rig = Rig(this, wrap = ::WireLog)
        val wire = rig.transport as WireLog
        rig.pair()
        assertThat(rig.link.write(EVENT_INDEX, Rig.SELECT_NEWEST)).isEqualTo(EncryptedWrite.Accepted)
        val newKey = rig.pump.exchangeKey(Random(9))
        assertThat(rig.session.install(rig.address, newKey, CounterTail(rig.session.rebootCounter!!, rig.store.session!!.readFloor))).isTrue()
        wire.clear()

        assertThat(rig.link.write(TEMP_BASAL_START_STOP, tempBasal)).isEqualTo(EncryptedWrite.Accepted)

        assertThat(wire.characteristics.first()).isEqualTo(EVENT_INDEX)
        assertThat(wire.characteristics.count { it == TEMP_BASAL_START_STOP }).isEqualTo(1)
    }

    @Test
    fun `a command write refused with a code other than 139 is returned and sent once`() = runTest {
        val cases = listOf(
            Triple(TEMP_BASAL_START_STOP, tempBasal, YpsoWriteStatus.VALUE_INVALID),
            Triple(TEMP_BASAL_START_STOP, tempBasal, YpsoWriteStatus.PUMP_STOPPED),
            Triple(BOLUS_START_STOP, bolus, YpsoWriteStatus.VALUE_INVALID),
            Triple(BOLUS_START_STOP, bolus, YpsoWriteStatus.PUMP_STOPPED)
        )
        for ((characteristic, body, status) in cases) {
            val (rig, wire) = wired().let { it.rig to it.wire }
            wire.answer = { if (it.characteristic == characteristic) GattWrite.Status(status.code) else null }

            assertThat(rig.link.write(characteristic, body)).isEqualTo(EncryptedWrite.Refused(status))

            assertThat(wire.characteristics.count { it == characteristic }).isEqualTo(1)
        }
    }

    @Test
    fun `every characteristic other than the four selectors is gated and never sent again after a 139`() = runTest {
        val selectors = setOf(EVENT_INDEX, YpsoCharacteristic.ALARM_INDEX, YpsoCharacteristic.SYSTEM_HISTORY_INDEX, YpsoCharacteristic.SETTING_ID)
        val commands = YpsoCharacteristic.entries.filter { it.framed } - selectors
        assertThat(commands).containsAtLeast(BOLUS_START_STOP, YpsoCharacteristic.SYSTEM_DATE, YpsoCharacteristic.SYSTEM_TIME, YpsoCharacteristic.SETTING_VALUE)
        for (characteristic in commands) {
            val (rig, wire) = wired().let { it.rig to it.wire }
            wire.acceptsFrames = { it == characteristic }
            wire.answer = { if (it.characteristic == characteristic) GattWrite.Status(YpsoWriteStatus.COUNTER_BELOW_FLOOR.code) else null }

            val result = rig.link.write(characteristic, byteArrayOf(1, 2, 3))

            assertThat(wire.characteristics).containsExactly(EVENT_INDEX, characteristic).inOrder()
            assertThat(result).isInstanceOf(EncryptedWrite.Unknown::class.java)
        }
    }

    @Test
    fun `the search resends the caller's body, and the gate selects the newest event`() = runTest {
        val (rig, wire) = wired().let { it.rig to it.wire }
        val ours = rig.store.session!!.writeCounter
        val selectFifth = (YpsoCommands.selectEvent(5) as YpsoEncoding.Ok).value
        rig.otherHolderSelects(ours + 1_000, rig.store.session!!.rebootCounter)
        rig.open()

        assertThat(rig.link.write(EVENT_INDEX, selectFifth)).isEqualTo(EncryptedWrite.Accepted)

        assertThat(wire.sends.size).isGreaterThan(2)
        assertThat(wire.bodies.toSet()).containsExactly(selectFifth.toList())
        rig.otherHolderSelects(wire.counters.last() + 1_000, rig.store.session!!.rebootCounter)
        rig.open()
        wire.clear()

        assertThat(rig.link.write(TEMP_BASAL_START_STOP, tempBasal)).isEqualTo(EncryptedWrite.Accepted)

        assertThat(wire.sends.size).isGreaterThan(2)
        assertThat(wire.bodies.dropLast(1).toSet()).containsExactly(Rig.SELECT_NEWEST.toList())
        assertThat(wire.bodies.last()).isEqualTo(tempBasal.toList())
    }

    private companion object {

        const val UNLISTED_STATUS = 133
    }
}
