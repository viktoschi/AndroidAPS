package app.aaps.pump.ypsopump.bench

import app.aaps.core.interfaces.pump.ble.BleAdapter
import app.aaps.core.interfaces.pump.ble.BleGatt
import app.aaps.core.interfaces.pump.ble.BondState
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic
import app.aaps.pump.ypsopump.protocol.ble.GattRead
import app.aaps.pump.ypsopump.protocol.ble.GattWrite
import app.aaps.pump.ypsopump.protocol.ble.YpsoBleTransport

/**
 * Every frame the probe moves passes here and is reported with its status and time, unless it succeeds while [quiet]. A write reaches the transport
 * only for the access password and the characteristics the running step declares in [writable], which must lie in
 * [WRITABLE]. Bonding, enabling Bluetooth and the generic GATT calls are refused; reading the bond state, scanning,
 * disconnecting and closing pass.
 */
class GuardedTransport(
    private val delegate: YpsoBleTransport,
    private val report: BenchReport,
    private val phone: BenchPhone,
    private val writable: Set<YpsoCharacteristic>
) : YpsoBleTransport by delegate {

    /** While set, a frame that succeeds is not reported; a failed one still is. */
    var quiet = false

    init {
        require(WRITABLE.containsAll(writable)) { "the probe never writes ${writable - WRITABLE}" }
    }

    override suspend fun read(characteristic: YpsoCharacteristic): GattRead {
        val started = phone.elapsedMillis()
        val read = delegate.read(characteristic)
        val took = phone.elapsedMillis() - started
        if (quiet && read is GattRead.Value) return read
        report.line(
            when (read) {
                is GattRead.Value   -> "    read  $characteristic: ${read.bytes.size} B${header(read.bytes, characteristic)}, status 0, $took ms"
                is GattRead.Status  -> "    read  $characteristic: status ${read.code}${statusNote(read.code)}, $took ms"
                GattRead.NoCallback -> "    read  $characteristic: no callback, $took ms"
            }
        )
        return read
    }

    override suspend fun write(characteristic: YpsoCharacteristic, value: ByteArray): GattWrite {
        if (characteristic != YpsoCharacteristic.ACCESS_PASSWORD && characteristic !in writable)
            throw ProbeRefusal("write to $characteristic refused: this step does not write it")
        val started = phone.elapsedMillis()
        val written = delegate.write(characteristic, value)
        val took = phone.elapsedMillis() - started
        if (quiet && written == GattWrite.Success) return written
        val shown = if (characteristic == YpsoCharacteristic.ACCESS_PASSWORD) "password (${value.size} B, not shown)" else "frame 0x%02x, ${value.size} B".format(value[0])
        report.line(
            when (written) {
                GattWrite.Success    -> "    write $characteristic: $shown, status 0, $took ms"
                is GattWrite.Status  -> "    write $characteristic: $shown, status ${written.code}${statusNote(written.code)}, $took ms"
                GattWrite.NoCallback -> "    write $characteristic: $shown, no callback, $took ms"
            }
        )
        return written
    }

    override suspend fun enableNotifications(characteristic: YpsoCharacteristic): GattWrite {
        if (characteristic != YpsoCharacteristic.BOLUS_NOTIFICATION) throw ProbeRefusal("notification enable of $characteristic refused")
        val started = phone.elapsedMillis()
        val written = delegate.enableNotifications(characteristic)
        report.line("    enable notifications $characteristic: $written, ${phone.elapsedMillis() - started} ms")
        return written
    }

    override val adapter: BleAdapter = object : BleAdapter {
        override fun enable() = refuse("enabling Bluetooth")
        override fun getDeviceName(address: String): String? = null
        override fun isDeviceBonded(address: String): Boolean = delegate.adapter.isDeviceBonded(address)
        override fun bondState(address: String): BondState = delegate.adapter.bondState(address)
        override fun createBond(address: String): Boolean = refuse("bonding")
        override fun removeBond(address: String) = refuse("removing the bond")
    }

    override val gatt: BleGatt = object : BleGatt {
        override fun connect(address: String): Boolean = refuse("the generic connect")
        override fun disconnect() = delegate.gatt.disconnect()
        override fun close() = delegate.gatt.close()
        override fun discoverServices() = refuse("the generic service discovery")
        override fun findCharacteristics(): Boolean = refuse("the generic characteristic lookup")
        override fun enableNotifications() = refuse("the generic notification enable")
        override fun writeCharacteristic(data: ByteArray) = refuse("the generic write")
        override fun requestConnectionPriority(priority: Int) = refuse("a connection priority request")
    }

    private fun refuse(what: String): Nothing = throw ProbeRefusal("$what refused: the probe never does it")

    private fun header(bytes: ByteArray, characteristic: YpsoCharacteristic): String =
        if ((characteristic.framed || characteristic == YpsoCharacteristic.EXTENDED_READ) && bytes.isNotEmpty()) ", frame 0x%02x".format(bytes[0]) else ""

    private fun statusNote(code: Int): String = if (code == 5 || code == 15) " (insufficient authentication or encryption: Android may repeat this operation)" else ""

    companion object {

        val WRITABLE = setOf(
            YpsoCharacteristic.SETTING_ID,
            YpsoCharacteristic.SETTING_VALUE,
            YpsoCharacteristic.SYSTEM_DATE,
            YpsoCharacteristic.SYSTEM_TIME,
            YpsoCharacteristic.EVENT_INDEX,
            YpsoCharacteristic.ALARM_INDEX,
            YpsoCharacteristic.SYSTEM_HISTORY_INDEX,
            YpsoCharacteristic.BOLUS_START_STOP,
            YpsoCharacteristic.TEMP_BASAL_START_STOP
        )
    }
}
