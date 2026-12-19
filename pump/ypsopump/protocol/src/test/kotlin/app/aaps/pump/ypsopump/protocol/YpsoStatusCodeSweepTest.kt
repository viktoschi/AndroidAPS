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
import app.aaps.pump.ypsopump.protocol.ble.writeMessage
import com.google.common.truth.Truth.assertWithMessage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/** Every status a callback can carry, on every frame: only the listed statuses come back named. */
class YpsoStatusCodeSweepTest {

    private val namedOnFinalWriteFrame = mapOf(
        130 to YpsoWriteStatus.VALUE_INVALID,
        134 to YpsoWriteStatus.TEMP_BASAL_RUNNING,
        135 to YpsoWriteStatus.PUMP_STOPPED,
        139 to YpsoWriteStatus.COUNTER_BELOW_FLOOR
    )

    private val namedOnRead = mapOf(
        131 to YpsoReadStatus.INVALID_ID,
        140 to YpsoReadStatus.KEY_NOT_ACCEPTED
    )

    private val codes = listOf(Int.MIN_VALUE, -256, -133, -1) + (1..255) + listOf(256, 65535, Int.MAX_VALUE)
    private val frameCount = 4

    @Test
    fun `a write names exactly the listed final frame statuses and nothing else`() = runTest {
        for (frame in 1..frameCount) {
            for (code in codes) {
                val named = namedOnFinalWriteFrame[code].takeIf { frame == frameCount }
                val expected = named?.let { MessageWrite.FinalFrameStatus(it) } ?: MessageWrite.UnknownOutcome(frame, code)
                assertWithMessage("status $code on frame $frame of $frameCount").that(write(frame, GattWrite.Status(code))).isEqualTo(expected)
            }
            assertWithMessage("no callback on frame $frame").that(write(frame, GattWrite.NoCallback)).isEqualTo(MessageWrite.UnknownOutcome(frame, null))
        }
        assertWithMessage("every frame 0").that(write(frameCount, GattWrite.Success)).isEqualTo(MessageWrite.Accepted)
    }

    @Test
    fun `a read names exactly the listed read statuses and nothing else`() = runTest {
        for (frame in 1..frameCount) {
            for (code in codes) {
                val expected = namedOnRead[code]?.let { MessageRead.ReadStatus(frame, it) } ?: MessageRead.UnknownOutcome(frame, code)
                assertWithMessage("status $code on frame $frame of $frameCount").that(read(frame, GattRead.Status(code))).isEqualTo(expected)
            }
            assertWithMessage("no callback on frame $frame").that(read(frame, GattRead.NoCallback)).isEqualTo(MessageRead.UnknownOutcome(frame, null))
        }
    }

    @Test
    fun `the status enums hold exactly the listed statuses`() {
        assertWithMessage("write statuses").that(YpsoWriteStatus.entries.associateBy { it.code }).isEqualTo(namedOnFinalWriteFrame)
        assertWithMessage("read statuses").that(YpsoReadStatus.entries.associateBy { it.code }).isEqualTo(namedOnRead)
    }

    private val frames = listOf(
        "142fd1c1c017eb4678c3d76ff187e084cb6782c8", "24458af9006a106c3385e60aed47898cab13c3df",
        "34a3656123c7a7a3de8d5c250269614216d7bc9e", "44d72b3f175dd6024a2c2d528e1ddf48"
    ).map { GattRead.Value(hex(it)) }

    private suspend fun write(atFrame: Int, result: GattWrite): MessageWrite =
        Scripted(writes = List(atFrame - 1) { GattWrite.Success } + result + List(frameCount - atFrame) { GattWrite.Success })
            .writeMessage(YpsoCharacteristic.BOLUS_START_STOP, ByteArray(67))

    private suspend fun read(atFrame: Int, result: GattRead): MessageRead =
        Scripted(reads = frames.take(atFrame - 1) + result + frames.drop(atFrame)).readMessage(YpsoCharacteristic.SYSTEM_STATUS)

    private class Scripted(reads: List<GattRead> = emptyList(), writes: List<GattWrite> = emptyList()) : YpsoBleTransport {

        private val reads = ArrayDeque(reads)
        private val writes = ArrayDeque(writes)
        override suspend fun read(characteristic: YpsoCharacteristic): GattRead = reads.removeFirst()
        override suspend fun write(characteristic: YpsoCharacteristic, value: ByteArray): GattWrite = writes.removeFirst()
        override suspend fun enableNotifications(characteristic: YpsoCharacteristic): GattWrite = GattWrite.Success
        override fun notifications(characteristic: YpsoCharacteristic): Flow<ByteArray> = emptyFlow()
        override fun bondedDevices(): List<ScannedDevice> = emptyList()
        override suspend fun connect(address: String): GattConnect = error("unused")
        override val link: StateFlow<GattLink> = MutableStateFlow(GattLink.Ready(1))
        override val adapter: BleAdapter get() = error("unused")
        override val scanner: BleScanner get() = error("unused")
        override val gatt: BleGatt get() = error("unused")
        override val pairingState: StateFlow<PairingState> = MutableStateFlow(PairingState())
        override fun updatePairingState(state: PairingState) = Unit
        override fun setListener(listener: BleTransportListener?) = Unit
    }
}
