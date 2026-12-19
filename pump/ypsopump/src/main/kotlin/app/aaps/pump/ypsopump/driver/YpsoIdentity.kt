package app.aaps.pump.ypsopump.driver

/** A YpsoPump advertises its serial in its name, and its Bluetooth address follows from the serial. */
data class YpsoIdentity(val serial: String, val address: String) {

    companion object {

        private val name = Regex("""YpsoPump_(10\d{6})""")

        fun addressFor(serial: String): String {
            val offset = serial.toInt() - SERIAL_BASE
            return "EC:2A:F0:%02X:%02X:%02X".format(offset ushr 16, (offset ushr 8) and 0xFF, offset and 0xFF)
        }

        /** Null unless [deviceName] is a YpsoPump's and [address] is the one its serial gives, in any case. */
        fun of(deviceName: String, address: String): YpsoIdentity? {
            val serial = name.matchEntire(deviceName)?.groupValues?.get(1) ?: return null
            return YpsoIdentity(serial, addressFor(serial)).takeIf { it.address.equals(address, ignoreCase = true) }
        }

        val DEVICE_NAME = name

        private const val SERIAL_BASE = 10_000_000
    }
}
