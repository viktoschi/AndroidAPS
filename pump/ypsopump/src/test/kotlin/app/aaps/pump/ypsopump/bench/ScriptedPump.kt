package app.aaps.pump.ypsopump.bench

import app.aaps.core.interfaces.pump.ble.BleAdapter
import app.aaps.core.interfaces.pump.ble.BleGatt
import app.aaps.core.interfaces.pump.ble.BleScanner
import app.aaps.core.interfaces.pump.ble.BleTransportListener
import app.aaps.core.interfaces.pump.ble.BondState
import app.aaps.core.interfaces.pump.ble.PairingState
import app.aaps.core.interfaces.pump.ble.ScannedDevice
import app.aaps.pump.ypsopump.protocol.CounterTail
import app.aaps.pump.ypsopump.protocol.YpsoAccessPassword
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic
import app.aaps.pump.ypsopump.protocol.YpsoChecksum
import app.aaps.pump.ypsopump.protocol.YpsoDecoding
import app.aaps.pump.ypsopump.protocol.YpsoEncoding
import app.aaps.pump.ypsopump.protocol.YpsoEnvelope
import app.aaps.pump.ypsopump.protocol.YpsoFraming
import app.aaps.pump.ypsopump.protocol.YpsoSafeVariable
import app.aaps.pump.ypsopump.protocol.ble.GattConnect
import app.aaps.pump.ypsopump.protocol.ble.GattLink
import app.aaps.pump.ypsopump.protocol.ble.GattRead
import app.aaps.pump.ypsopump.protocol.ble.GattWrite
import app.aaps.pump.ypsopump.protocol.ble.YpsoBleTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime

/**
 * A pump written for these tests: real framing and encryption, counters, settings, the event selector and the clock.
 * Its rules are the pump's observed behaviour where it is known; the rest are choices of the test that sets them.
 */
class ScriptedPump(private val key: ByteArray, private val address: String, private val scope: CoroutineScope, private val now: () -> Long = { 0L }) : YpsoBleTransport {

    class Write(val characteristic: YpsoCharacteristic, val plaintext: ByteArray, val counter: Long, val status: Int, val applied: Boolean)

    val ops = mutableListOf<String>()
    val writes = mutableListOf<Write>()

    var reboot = 21L
    var readCounter = 1000L
    var writeFloor = 4000L
    var reuseApplies = false
    var maxJump: Long? = null
    var reservoir = 0xFFFF_FFFFL
    val settings = mutableMapOf(1 to 3L).apply { for (id in 14..61) put(id, 40L + id) }
    var settingSelector = 14L
    var settingAdvancesOnValueRead = false
    var eventCount = 3000L
    var eventIndex = 5L
    var alarmIndex = 0L
    var systemIndex = 0L
    private var clockBase: LocalDateTime = LocalDateTime.of(2026, 12, 14, 12, 0, 0)
    private var clockSetAt = 0L
    var clockTicks = false
    val clock: LocalDateTime get() = if (clockTicks) clockBase.plusNanos((now() - clockSetAt) * 1_000_000) else clockBase
    var date: LocalDate
        get() = clock.toLocalDate()
        set(value) = setClock(LocalDateTime.of(value, clock.toLocalTime()))
    var time: LocalTime
        get() = clock.toLocalTime()
        set(value) = setClock(LocalDateTime.of(clock.toLocalDate(), value))

    fun setClock(value: LocalDateTime) {
        clockBase = value
        clockSetAt = now()
    }

    /** Setting 1 reports the running program; with this set, a write to it is accepted and changes nothing. */
    var programWritesIgnored = false
    var idleDropMillis: Long? = null
    var failFrame: Triple<YpsoCharacteristic, Int, Int>? = null
    var failFirstChangeFrame = false
    var failRead: (YpsoCharacteristic, Int) -> Int? = { _, _ -> null }
    var onRead: (YpsoCharacteristic) -> Unit = {}
    var onWrite: (YpsoCharacteristic, Int) -> Unit = { _, _ -> }
    var dropAfter: (Write) -> Boolean = { false }
    var mirror: (String) -> Unit = {}
    private val readCounts = mutableMapOf<YpsoCharacteristic, Int>()
    private var lastOp = 0L
    var clockWriteNeedsChecksum = true
    var connectResult: GattConnect = GattConnect.Ready(1)
    var advertiseAfterMillis: Long? = 2_000
    var bluetoothOn = true
    val unreadable = mutableSetOf<YpsoCharacteristic>()

    /** Returns a status that rejects the write without applying it, or null to let the pump's rules decide. */
    var reject: (Write) -> Int? = { null }
    var dropAfterWriteTo: YpsoCharacteristic? = null
    var onConnect: (Int) -> GattConnect? = { null }
    var onEventIndexRead: () -> Unit = {}
    private var connects = 0

    private val linkState = MutableStateFlow<GattLink>(GattLink.Closed)
    override val link: StateFlow<GattLink> = linkState
    private val incoming = mutableMapOf<YpsoCharacteristic, MutableList<ByteArray>>()
    private val extended = ArrayDeque<ByteArray>()

    private fun op(text: String) {
        val idle = idleDropMillis
        if (idle != null && linkState.value is GattLink.Ready && now() - lastOp > idle) drop(8)
        lastOp = now()
        ops += text
        mirror(text)
    }

    fun drop(status: Int) {
        linkState.value = GattLink.Dropped(status)
    }

    override suspend fun connect(address: String): GattConnect {
        op("connect")
        val result = onConnect(++connects) ?: connectResult
        if (result is GattConnect.Ready) linkState.value = GattLink.Ready(connects)
        return result
    }

    override suspend fun read(characteristic: YpsoCharacteristic): GattRead {
        op("R $characteristic")
        if (linkState.value !is GattLink.Ready) return GattRead.NoCallback
        if (characteristic == YpsoCharacteristic.EXTENDED_READ) return extended.removeFirstOrNull()?.let { GattRead.Value(it) } ?: GattRead.Status(1)
        if (characteristic in unreadable) return GattRead.Status(131)
        if (!characteristic.framed) return GattRead.Value(unframed(characteristic))
        val count = (readCounts[characteristic] ?: 0) + 1
        readCounts[characteristic] = count
        failRead(characteristic, count)?.let { return GattRead.Status(it) }
        onRead(characteristic)
        val body = respond(characteristic) ?: return GattRead.Status(131)
        val sealed = (YpsoEnvelope.seal(key, body, CounterTail(reboot, ++readCounter)) as YpsoEncoding.Ok).value
        val frames = (YpsoFraming.split(sealed) as YpsoEncoding.Ok).value
        extended.clear()
        extended.addAll(frames.drop(1))
        return GattRead.Value(frames.first())
    }

    override suspend fun write(characteristic: YpsoCharacteristic, value: ByteArray): GattWrite {
        op("W $characteristic")
        if (linkState.value !is GattLink.Ready) return GattWrite.NoCallback
        if (characteristic == YpsoCharacteristic.ACCESS_PASSWORD)
            return if (value.contentEquals((YpsoAccessPassword.forAddress(address) as YpsoEncoding.Ok).value)) GattWrite.Success else GattWrite.Status(3)
        onWrite(characteristic, (value[0].toInt() and 0xF0) shr 4)
        val frames = incoming.getOrPut(characteristic) { mutableListOf() }
        frames += value.copyOf()
        val number = (value[0].toInt() and 0xF0) shr 4
        val total = value[0].toInt() and 0x0F
        if (failFirstChangeFrame && number == 2 && characteristic in CHANGES) {
            failFirstChangeFrame = false
            incoming.remove(characteristic)
            return GattWrite.Status(133)
        }
        failFrame?.takeIf { it.first == characteristic && it.second == number }?.let {
            failFrame = null
            incoming.remove(characteristic)
            return GattWrite.Status(it.third)
        }
        if (number < total) return GattWrite.Success
        incoming.remove(characteristic)
        val status = receive(characteristic, (YpsoFraming.reassemble(frames) as YpsoDecoding.Ok).value)
        if (dropAfter(writes.last())) drop(19)
        if (dropAfterWriteTo == characteristic) {
            dropAfterWriteTo = null
            drop(19)
        }
        return if (status == 0) GattWrite.Success else GattWrite.Status(status)
    }

    override suspend fun enableNotifications(characteristic: YpsoCharacteristic): GattWrite {
        op("N $characteristic")
        return if (linkState.value is GattLink.Ready) GattWrite.Success else GattWrite.NoCallback
    }

    override fun notifications(characteristic: YpsoCharacteristic): Flow<ByteArray> = emptyFlow()
    override fun bondedDevices(): List<ScannedDevice> = emptyList()

    private fun receive(characteristic: YpsoCharacteristic, message: ByteArray): Int {
        val opened = when (val result = YpsoEnvelope.open(key, message)) {
            is YpsoDecoding.Ok -> result.value
            else               -> return 138.also { writes += Write(characteristic, ByteArray(0), -1, 138, false) }
        }
        val counter = opened.tail.counter
        val draft = Write(characteristic, opened.body, counter, 0, true)
        val rejected = reject(draft)
        val jumpTooFar = maxJump?.let { counter - writeFloor > it } == true
        val status = when {
            rejected != null                                  -> rejected
            opened.tail.reboot != reboot                      -> 139
            counter < writeFloor || jumpTooFar                -> 139
            counter == writeFloor                             -> 139
            else                                              -> 0
        }
        val applied = status == 0 || (status == 139 && counter == writeFloor && reuseApplies && rejected == null)
        if (applied) apply(characteristic, opened.body)
        if (status == 0) writeFloor = counter
        writes += Write(characteristic, opened.body, counter, status, applied)
        return status
    }

    private fun apply(characteristic: YpsoCharacteristic, body: ByteArray) {
        when (characteristic) {
            YpsoCharacteristic.SETTING_ID    -> settingSelector = glbOf(body)
            YpsoCharacteristic.SETTING_VALUE -> if (!(programWritesIgnored && settingSelector == 1L)) settings[settingSelector.toInt()] = glbOf(body)
            YpsoCharacteristic.EVENT_INDEX   -> eventIndex = glbOf(body)
            YpsoCharacteristic.ALARM_INDEX   -> alarmIndex = glbOf(body)
            YpsoCharacteristic.SYSTEM_HISTORY_INDEX -> systemIndex = glbOf(body)
            YpsoCharacteristic.SYSTEM_DATE   -> clockBytes(body, 4)?.let { date = LocalDate.of((it[0].toInt() and 0xFF) or ((it[1].toInt() and 0xFF) shl 8), it[2].toInt(), it[3].toInt()) }
            YpsoCharacteristic.SYSTEM_TIME   -> clockBytes(body, 3)?.let { time = LocalTime.of(it[0].toInt(), it[1].toInt(), it[2].toInt()) }
            else                             -> error("the scripted pump does not take writes to $characteristic")
        }
    }

    private fun clockBytes(body: ByteArray, size: Int): ByteArray? =
        if (clockWriteNeedsChecksum) (YpsoChecksum.strip(body, size + 2) as? YpsoDecoding.Ok)?.value else body.takeIf { it.size == size }

    private fun respond(characteristic: YpsoCharacteristic): ByteArray? = when (characteristic) {
        YpsoCharacteristic.SYSTEM_STATUS        -> YpsoChecksum.append(byteArrayOf(10) + u32(reservoir) + byteArrayOf(3) + u32(50) + u32(100) + u32(0))
        YpsoCharacteristic.SETTING_ID           -> glb(settingSelector)
        YpsoCharacteristic.SETTING_VALUE        -> settings[settingSelector.toInt()]?.let { glb(it) }?.also { if (settingAdvancesOnValueRead) settingSelector++ }
        YpsoCharacteristic.EVENT_COUNT          -> glb(eventCount)
        YpsoCharacteristic.EVENT_INDEX          -> glb(eventIndex).also { onEventIndexRead() }
        YpsoCharacteristic.EVENT_VALUE          -> row(eventIndex).also { eventIndex++ }
        YpsoCharacteristic.ALARM_COUNT          -> glb(200)
        YpsoCharacteristic.ALARM_INDEX          -> glb(alarmIndex)
        YpsoCharacteristic.ALARM_VALUE          -> ringRow(alarmIndex, if (alarmIndex % 2 == 0L) 101 else 104).also { alarmIndex++ }
        YpsoCharacteristic.SYSTEM_HISTORY_COUNT -> glb(600)
        YpsoCharacteristic.SYSTEM_HISTORY_INDEX -> glb(systemIndex)
        YpsoCharacteristic.SYSTEM_HISTORY_VALUE -> ringRow(systemIndex, 0).also { systemIndex++ }
        YpsoCharacteristic.SYSTEM_DATE          -> byteArrayOf(date.year.toByte(), (date.year shr 8).toByte(), date.monthValue.toByte(), date.dayOfMonth.toByte())
        YpsoCharacteristic.SYSTEM_TIME          -> byteArrayOf(time.hour.toByte(), time.minute.toByte(), time.second.toByte())
        else                                    -> null
    }

    private fun unframed(characteristic: YpsoCharacteristic): ByteArray = when (characteristic) {
        YpsoCharacteristic.MASTER_SOFTWARE_VERSION, YpsoCharacteristic.SUPERVISOR_SOFTWARE_VERSION -> "V05.00.52".toByteArray() + 0
        YpsoCharacteristic.HISTORY_SERVICE_VERSION                                                 -> "1.4".toByteArray() + 0
        else                                                                                       -> "1.3".toByteArray() + 0
    }

    private fun row(index: Long): ByteArray = ringRow(index, 14)

    private fun ringRow(index: Long, type: Int): ByteArray =
        YpsoChecksum.append(u32(842_796_136L - index * 60) + byteArrayOf(type.toByte()) + u16(if (type == 14) 10 else 0) + u16(0) + u16(0) + u32(47_877L - index) + u16(index.toInt()))

    private fun glb(value: Long): ByteArray = (YpsoSafeVariable.encode(value) as YpsoEncoding.Ok).value
    private fun glbOf(body: ByteArray): Long = (YpsoSafeVariable.decode(body) as YpsoDecoding.Ok).value
    private fun u32(value: Long) = byteArrayOf(value.toByte(), (value shr 8).toByte(), (value shr 16).toByte(), (value shr 24).toByte())
    private fun u16(value: Int) = byteArrayOf(value.toByte(), (value shr 8).toByte())

    override val adapter: BleAdapter = object : BleAdapter {
        override fun enable() = Unit
        override fun getDeviceName(address: String): String? = null
        override fun isDeviceBonded(address: String): Boolean = bondState(address) == BondState.BONDED
        override fun createBond(address: String): Boolean = false
        override fun removeBond(address: String) = Unit
        override fun bondState(address: String): BondState {
            op("bond state")
            return if (bluetoothOn) BondState.BONDED else BondState.NONE
        }
    }

    private val advertisements = MutableSharedFlow<ScannedDevice>(extraBufferCapacity = 8)
    override val scanner: BleScanner = object : BleScanner {
        override val scannedDevices: SharedFlow<ScannedDevice> = advertisements
        override fun startScan() {
            op("scan start")
            advertiseAfterMillis?.let { after ->
                scope.launch {
                    delay(after)
                    advertisements.emit(ScannedDevice("YpsoPump_10123456", "EC:2A:F0:00:00:01"))
                    advertisements.emit(ScannedDevice("YpsoPump_10123456", address.lowercase()))
                }
            }
        }

        override fun stopScan() {
            op("scan stop")
        }
    }

    override val gatt: BleGatt = object : BleGatt {
        override fun connect(address: String): Boolean = error("the probe uses the typed connect")
        override fun disconnect() {
            op("disconnect")
        }

        override fun close() {
            op("close")
            linkState.value = GattLink.Closed
        }

        override fun discoverServices() = Unit
        override fun findCharacteristics(): Boolean = true
        override fun enableNotifications() = error("the probe uses the typed notification enable")
        override fun writeCharacteristic(data: ByteArray) = error("the probe uses the typed write")
    }

    private companion object {

        val CHANGES = setOf(YpsoCharacteristic.SETTING_VALUE, YpsoCharacteristic.SYSTEM_DATE, YpsoCharacteristic.SYSTEM_TIME)
    }

    override val pairingState: StateFlow<PairingState> = MutableStateFlow(PairingState())
    override fun updatePairingState(state: PairingState) = Unit
    override fun setListener(listener: BleTransportListener?) = Unit
}
