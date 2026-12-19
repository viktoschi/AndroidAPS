package app.aaps.pump.ypsopump.emulator

import app.aaps.pump.ypsopump.protocol.YpsoChecksum
import java.time.LocalDate
import java.time.LocalTime

internal fun ByteArray.u8(offset: Int): Int = this[offset].toInt() and 0xFF

internal fun ByteArray.u32(offset: Int): Long =
    (0 until 4).fold(0L) { value, i -> value or (u8(offset + i).toLong() shl (8 * i)) }

internal fun u16(value: Int): ByteArray = byteArrayOf(value.toByte(), (value ushr 8).toByte())

internal fun u32(value: Long): ByteArray = ByteArray(4) { i -> (value ushr (8 * i)).toByte() }

internal object Bodies {

    const val LEVEL_UNKNOWN = 0xFFFFFFFFL

    fun systemStatus(mode: Int, reservoir: Long, batteryBars: Int, basal: Long, percent: Long, remaining: Long): ByteArray =
        YpsoChecksum.append(byteArrayOf(mode.toByte()) + u32(reservoir) + batteryBars.toByte() + u32(basal) + u32(percent) + u32(remaining))

    class Block(val state: Int, val sequence: Long, val injected: Long, val total: Long)

    fun bolusStatus(fast: Block, slow: Block, immediateInjected: Long, immediateTotal: Long, minutesElapsed: Long, minutesProgrammed: Long): ByteArray =
        YpsoChecksum.append(
            byteArrayOf(fast.state.toByte()) + u32(fast.sequence) + u32(fast.injected) + u32(fast.total) +
                byteArrayOf(slow.state.toByte()) + u32(slow.sequence) + u32(slow.injected) + u32(slow.total) +
                u32(immediateInjected) + u32(immediateTotal) + u32(minutesElapsed) + u32(minutesProgrammed)
        )

    fun historyRow(row: HistoryEntry, ringIndex: Int): ByteArray =
        YpsoChecksum.append(
            u32(row.pumpSeconds) + row.type.toByte() + u16(row.value1) + u16(row.value2) + u16(row.value3) + u32(row.sequence) + u16(ringIndex)
        )

    fun notification(fastState: Int, fastSequence: Long, slowState: Int, slowSequence: Long, counter: Int): ByteArray =
        YpsoChecksum.append(byteArrayOf(fastState.toByte()) + u32(fastSequence) + slowState.toByte() + u32(slowSequence) + counter.toByte())

    fun date(date: LocalDate): ByteArray = u16(date.year) + date.monthValue.toByte() + date.dayOfMonth.toByte()

    fun time(time: LocalTime): ByteArray = byteArrayOf(time.hour.toByte(), time.minute.toByte(), time.second.toByte())

    fun version(text: String): ByteArray = text.toByteArray(Charsets.US_ASCII) + 0
}
