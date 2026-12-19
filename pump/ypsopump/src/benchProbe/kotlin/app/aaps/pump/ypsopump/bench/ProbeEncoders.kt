package app.aaps.pump.ypsopump.bench

import app.aaps.pump.ypsopump.protocol.BolusBlock
import app.aaps.pump.ypsopump.protocol.YpsoChecksum
import app.aaps.pump.ypsopump.protocol.YpsoEncoding
import app.aaps.pump.ypsopump.protocol.YpsoSafeVariable
import java.time.LocalDate
import java.time.LocalTime

/** Plaintexts of writes the facts grade Reported. They stay here until the bench confirms them. */
object ProbeEncoders {

    // Reported by the SDK: a setting value is written as a GLB to the setting value characteristic.
    fun settingValue(value: Long): ByteArray = when (val glb = YpsoSafeVariable.encode(value)) {
        is YpsoEncoding.Ok      -> glb.value
        is YpsoEncoding.Refused -> throw ProbeRefusal("setting value $value: ${glb.reason}")
    }

    // Reported by the SDK: year u16 LE, month, day. The SDK adds a checksum; a date read carries none.
    fun date(date: LocalDate, checksum: Boolean): ByteArray {
        val bytes = byteArrayOf(date.year.toByte(), (date.year shr 8).toByte(), date.monthValue.toByte(), date.dayOfMonth.toByte())
        return if (checksum) YpsoChecksum.append(bytes) else bytes
    }

    // Reported by the SDK: hour, minute, second. The SDK adds a checksum; a time read carries none.
    fun time(time: LocalTime, checksum: Boolean): ByteArray {
        val bytes = byteArrayOf(time.hour.toByte(), time.minute.toByte(), time.second.toByte())
        return if (checksum) YpsoChecksum.append(bytes) else bytes
    }

    fun glb(value: Long): ByteArray = settingValue(value)

    // YpsoCommands.standardBolus's layout without its 30 U limit, for Q24: total u32 LE, duration 0, immediate 0, type 1, checksum.
    fun standardBolus(centiUnits: Long): ByteArray =
        YpsoChecksum.append(u32le(centiUnits) + u32le(0) + u32le(0) + byteArrayOf(BolusBlock.FAST.wire.toByte()))

    private fun u32le(value: Long): ByteArray = ByteArray(4) { (value shr (8 * it)).toByte() }
}
