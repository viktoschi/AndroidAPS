package app.aaps.pump.ypsopump.protocol

object YpsoChecksum {

    const val SIZE = 2
    private const val POLYNOMIAL = 0x04C11DB7

    fun of(data: ByteArray): ByteArray {
        val padded = data.copyOf((data.size + 3) / 4 * 4)
        var crc = -1
        for (block in padded.indices step 4) {
            for (i in 3 downTo 0) {
                crc = crc xor ((padded[block + i].toInt() and 0xFF) shl 24)
                repeat(8) { crc = if (crc < 0) (crc shl 1) xor POLYNOMIAL else crc shl 1 }
            }
        }
        return byteArrayOf(crc.toByte(), (crc ushr 8).toByte())
    }

    fun append(data: ByteArray): ByteArray = data + of(data)

    fun strip(body: ByteArray, expectedSize: Int): YpsoDecoding<ByteArray> {
        if (body.size != expectedSize) return YpsoDecoding.Malformed("length ${body.size}, expected $expectedSize")
        val data = body.copyOfRange(0, body.size - SIZE)
        return if (of(data).contentEquals(body.copyOfRange(body.size - SIZE, body.size))) YpsoDecoding.Ok(data)
        else YpsoDecoding.Malformed("checksum does not match")
    }
}
