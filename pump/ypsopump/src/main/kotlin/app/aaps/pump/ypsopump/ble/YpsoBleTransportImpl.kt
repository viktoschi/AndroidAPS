package app.aaps.pump.ypsopump.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.pump.ble.BleAdapter
import app.aaps.core.interfaces.pump.ble.BleGatt
import app.aaps.core.interfaces.pump.ble.BleScanner
import app.aaps.core.interfaces.pump.ble.BleTransportListener
import app.aaps.core.interfaces.pump.ble.BondState
import app.aaps.core.interfaces.pump.ble.PairingState
import app.aaps.core.interfaces.pump.ble.ScannedDevice
import app.aaps.core.utils.extensions.connectGattCompat
import app.aaps.core.utils.extensions.safeEnable
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic
import app.aaps.pump.ypsopump.protocol.ble.GattConnect
import app.aaps.pump.ypsopump.protocol.ble.GattLink
import app.aaps.pump.ypsopump.protocol.ble.GattRead
import app.aaps.pump.ypsopump.protocol.ble.GattStep
import app.aaps.pump.ypsopump.protocol.ble.GattWrite
import app.aaps.pump.ypsopump.protocol.ble.NOTIFICATION_CAPACITY
import app.aaps.pump.ypsopump.protocol.ble.NotificationOverflow
import app.aaps.pump.ypsopump.protocol.ble.OPTIONAL_CHARACTERISTICS
import app.aaps.pump.ypsopump.protocol.ble.YpsoBleTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/**
 * The only YpsoPump code that touches `BluetoothGatt`. Each operation returns what its callback said, or `NoCallback`
 * when none came; nothing is repeated, nothing reconnects, and one operation is in flight at a time.
 */
@SuppressLint("MissingPermission")
internal class YpsoBleTransportImpl(
    private val context: Context,
    private val aapsLogger: AAPSLogger,
    private val callbackTimeoutMillis: Long = CALLBACK_TIMEOUT_MILLIS,
    private val connectStepTimeoutMillis: Long = CALLBACK_TIMEOUT_MILLIS
) : YpsoBleTransport {

    private val bluetoothAdapter: BluetoothAdapter?
        get() = (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager?)?.adapter

    private val lock = Any()
    private val operations = Mutex()
    private val connects = Mutex()
    private val background = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var links = 0
    private var current: Connection? = null
    private var pending: Pending? = null
    private val _link = MutableStateFlow<GattLink>(GattLink.Closed)
    override val link: StateFlow<GattLink> = _link.asStateFlow()

    private sealed interface Phase {
        data class Answered(val status: Int) : Phase
        data class Dropped(val status: Int) : Phase
        data object Closed : Phase
    }

    private class Connection(val gatt: BluetoothGatt, val number: Int) {

        val connected = CompletableDeferred<Phase>()
        val discovered = CompletableDeferred<Phase>()
        var step = GattStep.CONNECTION
        var ready = false

        /** Why a callback ended this link before it was ready. */
        var ended: GattConnect? = null
        var found: Map<YpsoCharacteristic, BluetoothGattCharacteristic> = emptyMap()
        val notifications = YpsoCharacteristic.entries.associateWith { Channel<ByteArray>(NOTIFICATION_CAPACITY) }
    }

    private enum class Kind { READ, WRITE, DESCRIPTOR }

    private class Answer(val status: Int, val value: ByteArray?)

    private class Pending(val gatt: BluetoothGatt, val kind: Kind, val uuid: UUID) {

        /** Null when no callback came. */
        val answer = CompletableDeferred<Answer?>()
    }

    override val adapter: BleAdapter = Adapter()
    override val scanner: BleScanner = Scanner()
    override val gatt: BleGatt = Gatt()

    private val _pairingState = MutableStateFlow(PairingState())
    override val pairingState: StateFlow<PairingState> = _pairingState

    override fun updatePairingState(state: PairingState) {
        _pairingState.value = state
    }

    /** Never called: the link is [link], data comes back from each typed operation. */
    override fun setListener(listener: BleTransportListener?) = Unit

    override suspend fun connect(address: String): GattConnect {
        if (!connects.tryLock()) return GattConnect.AlreadyOpen
        try {
            val connection = when (val opened = open(address)) {
                is Opened.Not -> return opened.result
                is Opened.Yes -> opened.connection
            }
            return finish(connection)
        } finally {
            connects.unlock()
        }
    }

    private sealed interface Opened {
        class Yes(val connection: Connection) : Opened
        class Not(val result: GattConnect) : Opened
    }

    private fun linkOpen(): Boolean = _link.value.let { it == GattLink.Connecting || it is GattLink.Ready }

    private fun open(address: String): Opened = try {
        val adapter = bluetoothAdapter
        when {
            synchronized(lock) { linkOpen() }                                         -> Opened.Not(GattConnect.AlreadyOpen)
            adapter == null                                                           -> Opened.Not(GattConnect.Refused)
            !adapter.isEnabled                                                        -> Opened.Not(GattConnect.BluetoothOff)
            !hasPermission(Manifest.permission.BLUETOOTH_CONNECT)                     -> Opened.Not(GattConnect.Refused)
            !BluetoothAdapter.checkBluetoothAddress(address)                          -> Opened.Not(GattConnect.Refused)
            adapter.getRemoteDevice(address).bondState != BluetoothDevice.BOND_BONDED -> Opened.Not(GattConnect.NotBonded)
            else                                                                      -> synchronized(lock) {
                if (linkOpen()) return Opened.Not(GattConnect.AlreadyOpen)
                val gatt = adapter.getRemoteDevice(address).connectGattCompat(context, false, callback, BluetoothDevice.TRANSPORT_LE)
                    ?: return Opened.Not(GattConnect.Refused)
                val connection = Connection(gatt, ++links)
                current = connection
                _link.value = GattLink.Connecting
                Opened.Yes(connection)
            }
        }
    } catch (e: Exception) {
        aapsLogger.error(LTag.PUMPBTCOMM, "YpsoPump connect could not start", e)
        Opened.Not(GattConnect.Refused)
    }

    private suspend fun finish(connection: Connection): GattConnect {
        val outcome = try {
            establish(connection)
        } catch (e: CancellationException) {
            synchronized(lock) { if (current === connection) closeLocked(GattLink.Closed) }
            throw e
        } catch (e: Exception) {
            aapsLogger.error(LTag.PUMPBTCOMM, "YpsoPump connect failed", e)
            GattConnect.Refused
        }
        val result = synchronized(lock) {
            when {
                current !== connection       -> connection.ended ?: GattConnect.ClosedByCaller
                outcome is GattConnect.Ready -> {
                    connection.ready = true
                    _link.value = GattLink.Ready(connection.number)
                    outcome
                }

                else                         -> {
                    closeLocked(GattLink.Closed)
                    outcome
                }
            }
        }
        if (result !is GattConnect.Ready) aapsLogger.warn(LTag.PUMPBTCOMM, "YpsoPump connect ended $result")
        return result
    }

    private suspend fun establish(connection: Connection): GattConnect {
        awaitPhase(connection.connected, GattStep.CONNECTION)?.let { return it }
        if (!connection.gatt.discoverServices()) return GattConnect.Refused
        awaitPhase(connection.discovered, GattStep.SERVICE_DISCOVERY)?.let { return it }
        val missing = synchronized(lock) { YpsoCharacteristic.entries.toSet() - OPTIONAL_CHARACTERISTICS - connection.found.keys }
        return if (missing.isEmpty()) GattConnect.Ready(connection.number) else GattConnect.Incomplete(missing)
    }

    /** Null when the step succeeded. */
    private suspend fun awaitPhase(phase: CompletableDeferred<Phase>, step: GattStep): GattConnect? =
        when (val answer = withTimeoutOrNull(connectStepTimeoutMillis) { phase.await() }) {
            null, Phase.Closed -> GattConnect.NoCallback(step)
            is Phase.Dropped   -> GattConnect.Status(step, answer.status)
            is Phase.Answered  -> if (answer.status == BluetoothGatt.GATT_SUCCESS) null else GattConnect.Status(step, answer.status)
        }

    override suspend fun read(characteristic: YpsoCharacteristic): GattRead {
        val answer = operate(Kind.READ, characteristic) { gatt, target -> gatt.readCharacteristic(target) } ?: return GattRead.NoCallback
        return if (answer.status == BluetoothGatt.GATT_SUCCESS) GattRead.Value(answer.value ?: ByteArray(0)) else GattRead.Status(answer.status)
    }

    override suspend fun write(characteristic: YpsoCharacteristic, value: ByteArray): GattWrite {
        val bytes = value.copyOf()
        return operate(Kind.WRITE, characteristic) { gatt, target -> startWrite(gatt, target, bytes) }.toGattWrite()
    }

    override suspend fun enableNotifications(characteristic: YpsoCharacteristic): GattWrite =
        operate(Kind.DESCRIPTOR, characteristic) { gatt, target ->
            val descriptor = target.getDescriptor(UUID.fromString(YpsoCharacteristic.CLIENT_CHARACTERISTIC_CONFIG))
            descriptor != null && gatt.setCharacteristicNotification(target, true) && startDescriptorWrite(gatt, descriptor)
        }.toGattWrite()

    override fun notifications(characteristic: YpsoCharacteristic): Flow<ByteArray> =
        synchronized(lock) { current?.notifications?.getValue(characteristic) }?.receiveAsFlow() ?: emptyFlow()

    private fun Answer?.toGattWrite(): GattWrite = when {
        this == null                         -> GattWrite.NoCallback
        status == BluetoothGatt.GATT_SUCCESS -> GattWrite.Success
        else                                 -> GattWrite.Status(status)
    }

    /**
     * Null when no callback came: no ready link, Android refused or failed to start, the link dropped or the time ran
     * out. Once Android has the operation, the wait ignores the caller's cancellation, so no callback is left owed.
     */
    private suspend fun operate(kind: Kind, characteristic: YpsoCharacteristic, start: (BluetoothGatt, BluetoothGattCharacteristic) -> Boolean): Answer? =
        operations.withLock {
            val (operation, target) = synchronized(lock) {
                val connection = current?.takeIf { it.ready } ?: return@withLock null
                val target = connection.found[characteristic] ?: return@withLock null
                Pending(connection.gatt, kind, target.uuid).also { pending = it } to target
            }
            val started = try {
                start(operation.gatt, target)
            } catch (e: Exception) {
                aapsLogger.error(LTag.PUMPBTCOMM, "YpsoPump $kind of $characteristic failed to start", e)
                false
            }
            if (!started) {
                aapsLogger.warn(LTag.PUMPBTCOMM, "YpsoPump $kind of $characteristic not started")
                synchronized(lock) { if (pending === operation) pending = null }
                operation.answer.complete(null)
                return@withLock null
            }
            withContext(NonCancellable) {
                withTimeoutOrNull(callbackTimeoutMillis) { operation.answer.await() } ?: run {
                    if (operation.answer.complete(null)) abandon(operation.gatt, kind, characteristic)
                    operation.answer.await()
                }
            }
        }

    /** A callback that comes after its operation was given up must not answer a later one, so the link is closed. */
    private fun abandon(gatt: BluetoothGatt, kind: Kind, characteristic: YpsoCharacteristic) {
        synchronized(lock) {
            if (current?.gatt === gatt) closeLocked(GattLink.Abandoned)
        }
        aapsLogger.warn(LTag.PUMPBTCOMM, "YpsoPump $kind of $characteristic got no callback; link closed")
    }

    private fun closeLocked(next: GattLink) {
        current?.let { connection ->
            try {
                connection.gatt.close()
            } catch (e: Exception) {
                aapsLogger.error(LTag.PUMPBTCOMM, "YpsoPump GATT close failed", e)
            }
            connection.connected.complete(Phase.Closed)
            connection.discovered.complete(Phase.Closed)
            connection.notifications.values.forEach { it.close() }
        }
        current = null
        pending?.answer?.complete(null)
        pending = null
        _link.value = next
    }

    @Suppress("DEPRECATION")
    private fun startWrite(gatt: BluetoothGatt, target: BluetoothGattCharacteristic, value: ByteArray): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            gatt.writeCharacteristic(target, value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
        else {
            target.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            target.value = value
            gatt.writeCharacteristic(target)
        }

    @Suppress("DEPRECATION")
    private fun startDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            gatt.writeDescriptor(descriptor, YpsoCharacteristic.ENABLE_NOTIFICATION) == BluetoothStatusCodes.SUCCESS
        else {
            descriptor.value = YpsoCharacteristic.ENABLE_NOTIFICATION
            gatt.writeDescriptor(descriptor)
        }

    private fun settle(gatt: BluetoothGatt, kind: Kind, uuid: UUID, answer: Answer) {
        synchronized(lock) {
            val operation = pending ?: return
            if (operation.gatt !== gatt || operation.kind != kind || operation.uuid != uuid) return
            pending = null
            operation.answer.complete(answer)
        }
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    private val callback = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            synchronized(lock) {
                val connection = current
                if (connection?.gatt !== gatt) {
                    try {
                        gatt.close()
                    } catch (e: Exception) {
                        aapsLogger.error(LTag.PUMPBTCOMM, "YpsoPump stale GATT close failed", e)
                    }
                    return
                }
                if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                    connection.step = GattStep.SERVICE_DISCOVERY
                    connection.connected.complete(Phase.Answered(status))
                    return
                }
                if (status == BluetoothGatt.GATT_SUCCESS && newState != BluetoothProfile.STATE_DISCONNECTED) return
                if (!connection.ready) connection.ended = GattConnect.Status(connection.step, status)
                connection.connected.complete(Phase.Dropped(status))
                connection.discovered.complete(Phase.Dropped(status))
                closeLocked(if (connection.ready) GattLink.Dropped(status) else GattLink.Closed)
            }
            aapsLogger.warn(LTag.PUMPBTCOMM, "YpsoPump link down, status $status, state $newState")
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            synchronized(lock) {
                val connection = current?.takeIf { it.gatt === gatt } ?: return
                if (status == BluetoothGatt.GATT_SUCCESS) connection.found = characteristicsOf(gatt)
                connection.discovered.complete(Phase.Answered(status))
            }
        }

        override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) =
            settle(gatt, Kind.READ, characteristic.uuid, Answer(status, value.copyOf()))

        override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) =
            settle(gatt, Kind.READ, characteristic.uuid, Answer(status, characteristic.value?.copyOf()))

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) =
            settle(gatt, Kind.WRITE, characteristic.uuid, Answer(status, null))

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) =
            settle(gatt, Kind.DESCRIPTOR, descriptor.characteristic.uuid, Answer(status, null))

        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) =
            notify(gatt, characteristic.uuid, value)

        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) =
            notify(gatt, characteristic.uuid, characteristic.value ?: ByteArray(0))
    }

    private fun notify(gatt: BluetoothGatt, uuid: UUID, value: ByteArray) {
        synchronized(lock) {
            val connection = current?.takeIf { it.gatt === gatt } ?: return
            val source = connection.found.entries.firstOrNull { it.value.uuid == uuid }?.key ?: return
            val channel = connection.notifications.getValue(source)
            val sent = channel.trySend(value.copyOf())
            if (sent.isFailure && !sent.isClosed) {
                channel.close(NotificationOverflow(source))
                aapsLogger.error(LTag.PUMPBTCOMM, "YpsoPump notifications of $source overflowed")
            }
        }
    }

    private fun characteristicsOf(gatt: BluetoothGatt): Map<YpsoCharacteristic, BluetoothGattCharacteristic> = try {
        val offered = gatt.services.flatMap { it.characteristics }
        YpsoCharacteristic.entries.mapNotNull { wanted ->
            offered.firstOrNull { it.uuid == UUID.fromString(wanted.uuid) }?.let { wanted to it }
        }.toMap()
    } catch (e: Exception) {
        aapsLogger.error(LTag.PUMPBTCOMM, "YpsoPump services unreadable", e)
        emptyMap()
    }

    override fun bondedDevices(): List<ScannedDevice> = guarded("bonded devices", emptyList()) {
        if (!hasPermission(Manifest.permission.BLUETOOTH_CONNECT)) emptyList()
        else bluetoothAdapter?.bondedDevices.orEmpty().mapNotNull { device -> device.name?.let { ScannedDevice(it, device.address) } }
    }

    private fun hasPermission(permission: String): Boolean =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun device(address: String): BluetoothDevice? =
        if (BluetoothAdapter.checkBluetoothAddress(address)) bluetoothAdapter?.getRemoteDevice(address) else null

    private fun <T> guarded(what: String, fallback: T, block: () -> T): T = try {
        block()
    } catch (e: Exception) {
        aapsLogger.error(LTag.PUMPBTCOMM, "YpsoPump $what failed", e)
        fallback
    }

    private inner class Adapter : BleAdapter {

        override fun enable() {
            guarded("Bluetooth enable", Unit) { bluetoothAdapter?.safeEnable() }
        }

        override fun getDeviceName(address: String): String? = guarded("name", null) {
            if (hasPermission(Manifest.permission.BLUETOOTH_CONNECT)) device(address)?.name else null
        }

        override fun isDeviceBonded(address: String): Boolean = bondState(address) != BondState.NONE

        override fun bondState(address: String): BondState = guarded("bond state", BondState.NONE) {
            if (!hasPermission(Manifest.permission.BLUETOOTH_CONNECT)) BondState.NONE
            else when (device(address)?.bondState) {
                BluetoothDevice.BOND_BONDED  -> BondState.BONDED
                BluetoothDevice.BOND_BONDING -> BondState.BONDING
                else                         -> BondState.NONE
            }
        }

        override fun createBond(address: String): Boolean = guarded("bond", false) {
            hasPermission(Manifest.permission.BLUETOOTH_CONNECT) && device(address)?.createBond() == true
        }

        override fun removeBond(address: String) {
            guarded("bond removal", Unit) {
                if (hasPermission(Manifest.permission.BLUETOOTH_CONNECT)) device(address)?.let { it.javaClass.getMethod("removeBond").invoke(it) }
            }
        }
    }

    private inner class Scanner : BleScanner {

        private val found = MutableSharedFlow<ScannedDevice>(extraBufferCapacity = SCAN_BUFFER, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        override val scannedDevices: SharedFlow<ScannedDevice> = found
        private var scanCallback: ScanCallback? = null

        override fun startScan() {
            if (!hasPermission(Manifest.permission.BLUETOOTH_SCAN) || !hasPermission(Manifest.permission.BLUETOOTH_CONNECT)) return
            stopScan()
            val started = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult) {
                    val name = result.device?.name ?: return
                    if (name.startsWith(ADVERTISED_NAME_PREFIX)) found.tryEmit(ScannedDevice(name, result.device.address, result.scanRecord?.bytes, result.rssi))
                }
            }
            guarded("scan start", Unit) {
                bluetoothAdapter?.bluetoothLeScanner?.let {
                    it.startScan(started)
                    scanCallback = started
                }
            }
        }

        override fun stopScan() {
            val started = scanCallback ?: return
            scanCallback = null
            if (hasPermission(Manifest.permission.BLUETOOTH_SCAN)) guarded("scan stop", Unit) { bluetoothAdapter?.bluetoothLeScanner?.stopScan(started) }
        }
    }

    private inner class Gatt : BleGatt {

        /** Opens the link and finishes it in the background exactly as [YpsoBleTransport.connect] does. */
        override fun connect(address: String): Boolean {
            if (!connects.tryLock()) return false
            val connection = (open(address) as? Opened.Yes)?.connection
            if (connection == null) {
                connects.unlock()
                return false
            }
            background.launch {
                try {
                    finish(connection)
                } finally {
                    connects.unlock()
                }
            }
            return true
        }

        override fun disconnect() {
            guarded("disconnect", Unit) { synchronized(lock) { current?.gatt }?.disconnect() }
        }

        override fun close() {
            synchronized(lock) { closeLocked(GattLink.Closed) }
        }

        override fun discoverServices() {
            guarded("discovery", Unit) { synchronized(lock) { current?.gatt }?.discoverServices() }
        }

        override fun findCharacteristics(): Boolean = synchronized(lock) { current?.ready == true }

        /** Does nothing but warn: the pump has no single notifying characteristic, so use [YpsoBleTransport.enableNotifications]. */
        override fun enableNotifications() {
            aapsLogger.warn(LTag.PUMPBTCOMM, "YpsoPump generic enableNotifications ignored")
        }

        /** Does nothing but warn: a write without its characteristic and status could deliver twice, so use [YpsoBleTransport.write]. */
        override fun writeCharacteristic(data: ByteArray) {
            aapsLogger.warn(LTag.PUMPBTCOMM, "YpsoPump generic writeCharacteristic ignored")
        }
    }

    companion object {

        /** Chosen, not measured, for each GATT callback; it held through months of daily use. */
        const val CALLBACK_TIMEOUT_MILLIS = 8_000L

        const val ADVERTISED_NAME_PREFIX = "YpsoPump_"

        private const val SCAN_BUFFER = 64
    }
}
