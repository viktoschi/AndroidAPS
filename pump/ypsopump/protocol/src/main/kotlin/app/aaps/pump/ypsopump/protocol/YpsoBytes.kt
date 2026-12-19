package app.aaps.pump.ypsopump.protocol

internal fun ByteArray.u8(offset: Int): Int = this[offset].toInt() and 0xFF

internal fun ByteArray.u16le(offset: Int): Int = u8(offset) or (u8(offset + 1) shl 8)

internal fun ByteArray.u32le(offset: Int): Long =
    (u8(offset).toLong()) or (u8(offset + 1).toLong() shl 8) or (u8(offset + 2).toLong() shl 16) or (u8(offset + 3).toLong() shl 24)

internal fun ByteArray.u64le(offset: Int): ULong =
    u32le(offset).toULong() or (u32le(offset + 4).toULong() shl 32)

internal fun u32le(value: Long): ByteArray = byteArrayOf(
    value.toByte(), (value ushr 8).toByte(), (value ushr 16).toByte(), (value ushr 24).toByte()
)

internal fun u64le(value: Long): ByteArray = u32le(value and 0xFFFFFFFFL) + u32le(value ushr 32)

internal const val U32_MAX = 0xFFFFFFFFL
