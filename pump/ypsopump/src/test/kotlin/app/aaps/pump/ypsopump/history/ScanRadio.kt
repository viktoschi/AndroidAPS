package app.aaps.pump.ypsopump.history

import app.aaps.pump.ypsopump.emulator.YpsoEmulatorBleTransport
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic
import app.aaps.pump.ypsopump.protocol.YpsoDecoding
import app.aaps.pump.ypsopump.protocol.YpsoEncoding
import app.aaps.pump.ypsopump.protocol.YpsoEnvelope
import app.aaps.pump.ypsopump.protocol.YpsoFraming
import app.aaps.pump.ypsopump.protocol.ble.GattRead
import app.aaps.pump.ypsopump.protocol.ble.GattWrite
import app.aaps.pump.ypsopump.protocol.ble.YpsoBleTransport
import kotlinx.coroutines.awaitCancellation

/**
 * The radio between the link and the emulated pump, with faults a radio or a faulty pump could cause. It counts each
 * message read and each message written by characteristic. [afterRead] runs once a message's last frame has been read,
 * and [afterFirstFrame] once its first frame has, with how many messages of that characteristic were read so far; [rewrite] may replace a message's plaintext body
 * before it is sealed again under the pump's key; [damage] may change the sealed message itself; [stall] makes the
 * first frame of a read never answer and [stallWrite] the first frame of a write; [answerWrite] may answer a write's
 * final frame in the pump's place, and [afterWrite] runs once the pump answered a write's final frame.
 */
class ScanRadio(private val emulator: YpsoEmulatorBleTransport) : YpsoBleTransport by emulator {

    val reads = mutableMapOf<YpsoCharacteristic, Int>()
    val writes = mutableMapOf<YpsoCharacteristic, Int>()

    var afterRead: suspend (YpsoCharacteristic, Int) -> Unit = { _, _ -> }
    var afterFirstFrame: (YpsoCharacteristic, Int) -> Unit = { _, _ -> }
    var rewrite: (YpsoCharacteristic, Int, ByteArray) -> ByteArray? = { _, _, _ -> null }
    var damage: (YpsoCharacteristic, Int, ByteArray) -> ByteArray? = { _, _, _ -> null }
    var stall: (YpsoCharacteristic, Int) -> Boolean = { _, _ -> false }
    var stallWrite: (YpsoCharacteristic, Int) -> Boolean = { _, _ -> false }
    var answerWrite: (YpsoCharacteristic) -> GattWrite? = { null }
    var afterWrite: (YpsoCharacteristic, GattWrite) -> Unit = { _, _ -> }

    private var reading: YpsoCharacteristic? = null
    private val queued = ArrayDeque<ByteArray>()

    fun readsOf(characteristic: YpsoCharacteristic): Int = reads[characteristic] ?: 0
    fun writesOf(characteristic: YpsoCharacteristic): Int = writes[characteristic] ?: 0

    override suspend fun read(characteristic: YpsoCharacteristic): GattRead {
        if (characteristic == YpsoCharacteristic.EXTENDED_READ && queued.isNotEmpty()) return frame(queued.removeFirst())
        if (characteristic == YpsoCharacteristic.EXTENDED_READ) return emulator.read(characteristic).also { finishIfLast(it) }
        queued.clear()
        val ordinal = readsOf(characteristic) + 1
        if (stall(characteristic, ordinal)) awaitCancellation()
        val first = emulator.read(characteristic)
        if (first !is GattRead.Value || !characteristic.framed) return first
        reads[characteristic] = ordinal
        reading = characteristic
        val total = (YpsoFraming.totalFrames(first.bytes) as? YpsoDecoding.Ok)?.value ?: return first
        val frames = mutableListOf(first.bytes)
        repeat(total - 1) { frames += (emulator.read(YpsoCharacteristic.EXTENDED_READ) as GattRead.Value).bytes }
        val message = (YpsoFraming.reassemble(frames) as YpsoDecoding.Ok).value
        val replaced = changed(characteristic, ordinal, message)
        queued.addAll((YpsoFraming.split(replaced) as YpsoEncoding.Ok).value)
        return frame(queued.removeFirst()).also { afterFirstFrame(characteristic, ordinal) }
    }

    private fun changed(characteristic: YpsoCharacteristic, ordinal: Int, message: ByteArray): ByteArray {
        val opened = (YpsoEnvelope.open(emulator.pump.key, message) as YpsoDecoding.Ok).value
        val resealed = rewrite(characteristic, ordinal, opened.body)?.let { (YpsoEnvelope.seal(emulator.pump.key, it, opened.tail) as YpsoEncoding.Ok).value } ?: message
        return damage(characteristic, ordinal, resealed) ?: resealed
    }

    private suspend fun frame(bytes: ByteArray): GattRead {
        val value = GattRead.Value(bytes)
        finishIfLast(value)
        return value
    }

    private suspend fun finishIfLast(read: GattRead) {
        val bytes = (read as? GattRead.Value)?.bytes ?: return
        val header = bytes[0].toInt() and 0xFF
        val characteristic = reading ?: return
        if (header ushr 4 == header and 0x0F && queued.isEmpty()) {
            reading = null
            afterRead(characteristic, readsOf(characteristic))
        }
    }

    override suspend fun write(characteristic: YpsoCharacteristic, value: ByteArray): GattWrite {
        if (!characteristic.framed || value.isEmpty()) return emulator.write(characteristic, value)
        val header = value[0].toInt() and 0xFF
        if (header ushr 4 == 1) {
            if (stallWrite(characteristic, writesOf(characteristic) + 1)) awaitCancellation()
            writes[characteristic] = writesOf(characteristic) + 1
        }
        if (header ushr 4 == header and 0x0F) {
            answerWrite(characteristic)?.let { return it }
            return emulator.write(characteristic, value).also { afterWrite(characteristic, it) }
        }
        return emulator.write(characteristic, value)
    }
}
