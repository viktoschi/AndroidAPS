package app.aaps.pump.ypsopump.protocol

data class FirmwareVersion(val major: Int, val minor: Int, val patch: Int) : Comparable<FirmwareVersion> {

    override fun compareTo(other: FirmwareVersion): Int = compareValuesBy(this, other, { it.major }, { it.minor }, { it.patch })
}

data class ServiceVersion(val major: Int, val minor: Int)

/** Version strings are unencrypted ASCII. */
object YpsoVersions {

    private val firmware = Regex("""V(\d{2})\.(\d{2})\.(\d{2})""")
    private val service = Regex("""(\d+)\.(\d+)""")

    fun decodeFirmware(value: ByteArray): YpsoDecoding<FirmwareVersion> {
        if (value.size != 10 || value.last() != 0.toByte()) return YpsoDecoding.Malformed("firmware version is not 9 characters and NUL")
        val match = firmware.matchEntire(String(value, 0, 9, Charsets.US_ASCII))
            ?: return YpsoDecoding.Malformed("firmware version is not Vxx.yy.zz")
        val (major, minor, patch) = match.destructured
        return YpsoDecoding.Ok(FirmwareVersion(major.toInt(), minor.toInt(), patch.toInt()))
    }

    fun decodeServiceVersion(value: ByteArray): YpsoDecoding<ServiceVersion> {
        val text = String(if (value.lastOrNull() == 0.toByte()) value.copyOf(value.size - 1) else value, Charsets.US_ASCII)
        val match = service.matchEntire(text) ?: return YpsoDecoding.Malformed("service version is not x.y")
        val major = match.groupValues[1].toIntOrNull()
        val minor = match.groupValues[2].toIntOrNull()
        if (major == null || minor == null) return YpsoDecoding.Malformed("service version number out of range")
        return YpsoDecoding.Ok(ServiceVersion(major, minor))
    }
}
