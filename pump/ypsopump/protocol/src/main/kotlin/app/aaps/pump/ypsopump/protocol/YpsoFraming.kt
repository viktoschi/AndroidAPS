package app.aaps.pump.ypsopump.protocol

object YpsoFraming {

    const val FRAME_SIZE = 20
    const val PAYLOAD_SIZE = FRAME_SIZE - 1
    const val MAX_FRAMES = 15

    fun split(message: ByteArray): YpsoEncoding<List<ByteArray>> {
        if (message.isEmpty()) return YpsoEncoding.Refused("empty message")
        val total = (message.size + PAYLOAD_SIZE - 1) / PAYLOAD_SIZE
        if (total > MAX_FRAMES) return YpsoEncoding.Refused("${message.size} bytes need $total frames, at most $MAX_FRAMES fit")
        return YpsoEncoding.Ok(List(total) { index ->
            val start = index * PAYLOAD_SIZE
            byteArrayOf((((index + 1) shl 4) or total).toByte()) + message.copyOfRange(start, minOf(start + PAYLOAD_SIZE, message.size))
        })
    }

    fun totalFrames(firstFrame: ByteArray): YpsoDecoding<Int> = header(firstFrame, 1, null)

    /** Checks frame [number] of a message whose first frame declared [total]; returns the total. */
    fun checkFrame(frame: ByteArray, number: Int, total: Int): YpsoDecoding<Int> = header(frame, number, total)

    /** Frame 1 of a read comes from the named characteristic, frames 2..n from [YpsoCharacteristic.EXTENDED_READ]. */
    fun readSource(named: YpsoCharacteristic, frameNumber: Int): YpsoCharacteristic =
        if (frameNumber == 1) named else YpsoCharacteristic.EXTENDED_READ

    fun reassemble(frames: List<ByteArray>): YpsoDecoding<ByteArray> {
        if (frames.isEmpty()) return YpsoDecoding.Malformed("no frames")
        val total = when (val first = totalFrames(frames.first())) {
            is YpsoDecoding.Ok      -> first.value
            is YpsoDecoding.Failure -> return first
        }
        if (frames.size != total) return YpsoDecoding.Malformed("${frames.size} frames, header says $total")
        frames.forEachIndexed { index, frame ->
            val checked = header(frame, index + 1, total)
            if (checked is YpsoDecoding.Failure) return checked
        }
        return YpsoDecoding.Ok(frames.fold(ByteArray(0)) { message, frame -> message + frame.copyOfRange(1, frame.size) })
    }

    private fun header(frame: ByteArray, expectedNumber: Int, expectedTotal: Int?): YpsoDecoding<Int> {
        if (frame.size !in 2..FRAME_SIZE) return YpsoDecoding.Malformed("frame of ${frame.size} bytes")
        val number = frame.u8(0) ushr 4
        val total = frame.u8(0) and 0x0F
        return when {
            total == 0                                    -> YpsoDecoding.NotUnderstood("frame total 0")
            expectedTotal != null && total != expectedTotal -> YpsoDecoding.Malformed("frame total changed from $expectedTotal to $total")
            number != expectedNumber                      -> YpsoDecoding.Malformed("frame $number where $expectedNumber was due")
            number < total && frame.size != FRAME_SIZE    -> YpsoDecoding.Malformed("frame $number of $total has ${frame.size} bytes")
            else                                          -> YpsoDecoding.Ok(total)
        }
    }
}
