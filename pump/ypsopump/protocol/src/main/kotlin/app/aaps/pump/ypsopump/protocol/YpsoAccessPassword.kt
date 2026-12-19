package app.aaps.pump.ypsopump.protocol

import java.security.MessageDigest

/** Written unencrypted to [YpsoCharacteristic.ACCESS_PASSWORD]. */
object YpsoAccessPassword {

    // The same for every pump.
    private val salt = byteArrayOf(0x4F, 0xC2.toByte(), 0x45, 0x4D, 0x9B.toByte(), 0x81.toByte(), 0x59, 0xA4.toByte(), 0x93.toByte(), 0xBB.toByte())
    private val address = Regex("""[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}""")

    fun forAddress(bluetoothAddress: String): YpsoEncoding<ByteArray> {
        if (!address.matches(bluetoothAddress)) return YpsoEncoding.Refused("not a Bluetooth address in AA:BB:CC:DD:EE:FF form")
        val octets = bluetoothAddress.split(':').map { it.toInt(16).toByte() }.toByteArray()
        return YpsoEncoding.Ok(MessageDigest.getInstance("MD5").digest(octets + salt))
    }
}
