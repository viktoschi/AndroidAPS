package app.aaps.pump.ypsopump.protocol

import app.aaps.core.interfaces.pump.ble.BleAdapter
import app.aaps.core.interfaces.pump.ble.BleGatt
import app.aaps.core.interfaces.pump.ble.BleScanner
import app.aaps.core.interfaces.pump.ble.BleTransportListener
import app.aaps.core.interfaces.pump.ble.PairingState
import app.aaps.core.interfaces.pump.ble.ScannedDevice
import app.aaps.pump.ypsopump.protocol.ble.GattConnect
import app.aaps.pump.ypsopump.protocol.ble.GattLink
import app.aaps.pump.ypsopump.protocol.ble.GattRead
import app.aaps.pump.ypsopump.protocol.ble.GattWrite
import app.aaps.pump.ypsopump.protocol.ble.MessageRead
import app.aaps.pump.ypsopump.protocol.ble.MessageWrite
import app.aaps.pump.ypsopump.protocol.ble.YpsoBleTransport
import app.aaps.pump.ypsopump.protocol.ble.readMessage
import app.aaps.pump.ypsopump.protocol.ble.writeAccessPassword
import app.aaps.pump.ypsopump.protocol.ble.writeMessage
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class YpsoMessagesTest {

    private class ScriptedTransport : YpsoBleTransport {

        private val reads = mutableMapOf<YpsoCharacteristic, ArrayDeque<GattRead>>()
        private val writes = ArrayDeque<GattWrite>()
        val readLog = mutableListOf<YpsoCharacteristic>()
        val written = mutableListOf<Pair<YpsoCharacteristic, ByteArray>>()
        val linkState = MutableStateFlow<GattLink>(GattLink.Ready(1))
        var afterEach: () -> Unit = {}

        fun reply(characteristic: YpsoCharacteristic, vararg results: GattRead) = apply {
            reads.getOrPut(characteristic) { ArrayDeque() }.addAll(results)
        }

        fun answers(vararg results: GattWrite) = apply { writes.addAll(results) }

        fun statuses(vararg codes: Int) = answers(*codes.map { if (it == 0) GattWrite.Success else GattWrite.Status(it) }.toTypedArray())

        override suspend fun read(characteristic: YpsoCharacteristic): GattRead {
            readLog += characteristic
            return reads.getValue(characteristic).removeFirst().also { afterEach() }
        }

        override suspend fun write(characteristic: YpsoCharacteristic, value: ByteArray): GattWrite {
            written += characteristic to value
            return writes.removeFirst().also { afterEach() }
        }

        override suspend fun enableNotifications(characteristic: YpsoCharacteristic): GattWrite = GattWrite.Success
        override fun notifications(characteristic: YpsoCharacteristic): Flow<ByteArray> = emptyFlow()
        override fun bondedDevices(): List<ScannedDevice> = emptyList()
        override suspend fun connect(address: String): GattConnect = error("unused")
        override val link: StateFlow<GattLink> = linkState
        override val adapter: BleAdapter get() = error("unused")
        override val scanner: BleScanner get() = error("unused")
        override val gatt: BleGatt get() = error("unused")
        override val pairingState: StateFlow<PairingState> = MutableStateFlow(PairingState())
        override fun updatePairingState(state: PairingState) = Unit
        override fun setListener(listener: BleTransportListener?) = Unit
    }

    private val frames = listOf(
        "142fd1c1c017eb4678c3d76ff187e084cb6782c8", "24458af9006a106c3385e60aed47898cab13c3df",
        "34a3656123c7a7a3de8d5c250269614216d7bc9e", "44d72b3f175dd6024a2c2d528e1ddf48"
    ).map { GattRead.Value(hex(it)) }

    @Test
    fun `a read takes frame 1 from the named characteristic and the rest from extended read`() = runTest {
        val transport = ScriptedTransport()
            .reply(YpsoCharacteristic.SYSTEM_STATUS, frames[0])
            .reply(YpsoCharacteristic.EXTENDED_READ, frames[1], frames[2], frames[3])
        val read = transport.readMessage(YpsoCharacteristic.SYSTEM_STATUS)
        assertThat(read).isInstanceOf(MessageRead.Received::class.java)
        assertThat((read as MessageRead.Received).message.size).isEqualTo(72)
        assertThat(transport.readLog).containsExactly(
            YpsoCharacteristic.SYSTEM_STATUS, YpsoCharacteristic.EXTENDED_READ, YpsoCharacteristic.EXTENDED_READ, YpsoCharacteristic.EXTENDED_READ
        ).inOrder()
    }

    @Test
    fun `read statuses graded seen are named and others are unknown`() = runTest {
        val transport = ScriptedTransport()
            .reply(YpsoCharacteristic.SYSTEM_STATUS, frames[0])
            .reply(YpsoCharacteristic.EXTENDED_READ, frames[1], GattRead.Status(140))
        assertThat(transport.readMessage(YpsoCharacteristic.SYSTEM_STATUS)).isEqualTo(MessageRead.ReadStatus(3, YpsoReadStatus.KEY_NOT_ACCEPTED))
        assertThat(ScriptedTransport().reply(YpsoCharacteristic.SETTING_VALUE, GattRead.Status(131)).readMessage(YpsoCharacteristic.SETTING_VALUE))
            .isEqualTo(MessageRead.ReadStatus(1, YpsoReadStatus.INVALID_ID))
        assertThat(ScriptedTransport().reply(YpsoCharacteristic.SETTING_VALUE, GattRead.Status(133)).readMessage(YpsoCharacteristic.SETTING_VALUE))
            .isEqualTo(MessageRead.UnknownOutcome(1, 133))
        assertThat(ScriptedTransport().reply(YpsoCharacteristic.SETTING_VALUE, GattRead.NoCallback).readMessage(YpsoCharacteristic.SETTING_VALUE))
            .isEqualTo(MessageRead.UnknownOutcome(1, null))
    }

    @Test
    fun `a frame out of order ends the read`() = runTest {
        val transport = ScriptedTransport()
            .reply(YpsoCharacteristic.SYSTEM_STATUS, frames[0])
            .reply(YpsoCharacteristic.EXTENDED_READ, frames[2], frames[1], frames[3])
        assertThat(transport.readMessage(YpsoCharacteristic.SYSTEM_STATUS)).isInstanceOf(MessageRead.BadFrames::class.java)
        assertThat(transport.readLog).hasSize(2)
    }

    @Test
    fun `a read stops with an unknown outcome when the link changes between frames`() = runTest {
        val transport = ScriptedTransport()
            .reply(YpsoCharacteristic.SYSTEM_STATUS, frames[0])
            .reply(YpsoCharacteristic.EXTENDED_READ, frames[1], frames[2], frames[3])
        transport.afterEach = { transport.linkState.value = GattLink.Dropped(8) }
        assertThat(transport.readMessage(YpsoCharacteristic.SYSTEM_STATUS)).isEqualTo(MessageRead.UnknownOutcome(2, null))
        assertThat(transport.readLog).containsExactly(YpsoCharacteristic.SYSTEM_STATUS)
    }

    @Test
    fun `a write stops with an unknown outcome when the link changes between frames`() = runTest {
        val transport = ScriptedTransport().statuses(0, 0, 0, 0)
        transport.afterEach = { transport.linkState.value = GattLink.Ready(2) }
        assertThat(transport.writeMessage(YpsoCharacteristic.SETTING_ID, ByteArray(68))).isEqualTo(MessageWrite.UnknownOutcome(2, null))
        assertThat(transport.written).hasSize(1)
    }

    @Test
    fun `a write is accepted only when every frame returns 0`() = runTest {
        val transport = ScriptedTransport().statuses(0, 0, 0, 0)
        assertThat(transport.writeMessage(YpsoCharacteristic.SETTING_ID, ByteArray(68))).isEqualTo(MessageWrite.Accepted)
        assertThat(transport.written.map { it.second[0].toInt() }).containsExactly(0x14, 0x24, 0x34, 0x44).inOrder()
    }

    @Test
    fun `final frame statuses graded seen for a write are named and nothing is sent again`() = runTest {
        mapOf(130 to YpsoWriteStatus.VALUE_INVALID, 134 to YpsoWriteStatus.TEMP_BASAL_RUNNING, 135 to YpsoWriteStatus.PUMP_STOPPED, 139 to YpsoWriteStatus.COUNTER_BELOW_FLOOR)
            .forEach { (code, status) ->
                val transport = ScriptedTransport().statuses(0, 0, 0, code)
                assertThat(transport.writeMessage(YpsoCharacteristic.SETTING_ID, ByteArray(68))).isEqualTo(MessageWrite.FinalFrameStatus(status))
                assertThat(transport.written).hasSize(4)
            }
    }

    @Test
    fun `a final frame whose callback was lost is not a refusal`() = runTest {
        val transport = ScriptedTransport().answers(GattWrite.Success, GattWrite.Success, GattWrite.Success, GattWrite.NoCallback)
        assertThat(transport.writeMessage(YpsoCharacteristic.BOLUS_START_STOP, ByteArray(67))).isEqualTo(MessageWrite.UnknownOutcome(4, null))
        assertThat(transport.written).hasSize(4)
    }

    @Test
    fun `a final frame status not graded seen for a write is not a refusal`() = runTest {
        listOf(133, 140, 141, -1).forEach {
            val transport = ScriptedTransport().statuses(0, 0, 0, it)
            assertThat(transport.writeMessage(YpsoCharacteristic.BOLUS_START_STOP, ByteArray(67))).isEqualTo(MessageWrite.UnknownOutcome(4, it))
        }
    }

    @Test
    fun `any status or lost callback before the final frame is an unknown outcome and stops the write`() = runTest {
        val status = ScriptedTransport().statuses(0, 139)
        assertThat(status.writeMessage(YpsoCharacteristic.BOLUS_START_STOP, ByteArray(67))).isEqualTo(MessageWrite.UnknownOutcome(2, 139))
        assertThat(status.written).hasSize(2)
        val lost = ScriptedTransport().answers(GattWrite.NoCallback)
        assertThat(lost.writeMessage(YpsoCharacteristic.BOLUS_START_STOP, ByteArray(67))).isEqualTo(MessageWrite.UnknownOutcome(1, null))
        assertThat(lost.written).hasSize(1)
    }

    @Test
    fun `a message too long for 15 frames is unsendable and nothing is written`() = runTest {
        val transport = ScriptedTransport()
        assertThat(transport.writeMessage(YpsoCharacteristic.SETTING_ID, ByteArray(286))).isInstanceOf(MessageWrite.Unsendable::class.java)
        assertThat(transport.writeMessage(YpsoCharacteristic.SETTING_ID, ByteArray(0))).isInstanceOf(MessageWrite.Unsendable::class.java)
        assertThat(transport.written).isEmpty()
    }

    @Test
    fun `a bad first frame ends the read before any extended read`() = runTest {
        listOf("24" + "00".repeat(19), "2401", "1001", "14", "1400").forEach { first ->
            val transport = ScriptedTransport().reply(YpsoCharacteristic.SYSTEM_STATUS, GattRead.Value(hex(first)))
            assertThat(transport.readMessage(YpsoCharacteristic.SYSTEM_STATUS)).isInstanceOf(MessageRead.BadFrames::class.java)
            assertThat(transport.readLog).containsExactly(YpsoCharacteristic.SYSTEM_STATUS)
        }
    }

    @Test
    fun `framed helpers refuse characteristics that carry no framed messages`() = runTest {
        val transport = ScriptedTransport().statuses(0)
        listOf(YpsoCharacteristic.ACCESS_PASSWORD, YpsoCharacteristic.BOLUS_NOTIFICATION, YpsoCharacteristic.MASTER_SOFTWARE_VERSION, YpsoCharacteristic.EXTENDED_READ)
            .forEach { assertThat(transport.writeMessage(it, ByteArray(16))).isInstanceOf(MessageWrite.Unsendable::class.java) }
        assertThat(transport.written).isEmpty()
        listOf(YpsoCharacteristic.ACCESS_PASSWORD, YpsoCharacteristic.CONTROL_SERVICE_VERSION, YpsoCharacteristic.EXTENDED_READ)
            .forEach { assertThat(transport.readMessage(it)).isEqualTo(MessageRead.NotFramed(it)) }
        assertThat(transport.readLog).isEmpty()
    }

    @Test
    fun `the access password is written raw to its own characteristic`() = runTest {
        val transport = ScriptedTransport().statuses(0)
        assertThat(transport.writeAccessPassword("02:00:00:00:00:01").ok()).isEqualTo(GattWrite.Success)
        assertThat(transport.written.single().first).isEqualTo(YpsoCharacteristic.ACCESS_PASSWORD)
        assertThat(transport.written.single().second.toHex()).isEqualTo("34658283fa6b9a51def7cd274e1507a3")
        assertThat(transport.writeAccessPassword("not an address")).isInstanceOf(YpsoEncoding.Refused::class.java)
        assertThat(transport.written).hasSize(1)
    }

    @Test
    fun `a status of 0 cannot be expressed as a failure`() {
        assertThrows(IllegalArgumentException::class.java) { GattWrite.Status(0) }
        assertThrows(IllegalArgumentException::class.java) { GattRead.Status(0) }
    }
}
