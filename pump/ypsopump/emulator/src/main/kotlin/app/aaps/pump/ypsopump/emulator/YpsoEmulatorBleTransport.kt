package app.aaps.pump.ypsopump.emulator

import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.pump.ble.BleAdapter
import app.aaps.core.interfaces.pump.ble.BleGatt
import app.aaps.core.interfaces.pump.ble.BleScanner
import app.aaps.core.interfaces.pump.ble.BleTransportListener
import app.aaps.core.interfaces.pump.ble.PairingState
import app.aaps.core.interfaces.pump.ble.ScannedDevice
import app.aaps.core.interfaces.pump.emulator.EmulatedAlarm
import app.aaps.core.interfaces.pump.emulator.EmulatedCommand
import app.aaps.core.interfaces.pump.emulator.EmulatedPumpState
import app.aaps.core.interfaces.pump.emulator.EmulatorSpeed
import app.aaps.core.interfaces.pump.emulator.PumpEmulatorControl
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic
import app.aaps.pump.ypsopump.protocol.ble.GattConnect
import app.aaps.pump.ypsopump.protocol.ble.GattLink
import app.aaps.pump.ypsopump.protocol.ble.GattRead
import app.aaps.pump.ypsopump.protocol.ble.GattStep
import app.aaps.pump.ypsopump.protocol.ble.GattWrite
import app.aaps.pump.ypsopump.protocol.ble.NOTIFICATION_CAPACITY
import app.aaps.pump.ypsopump.protocol.ble.NotificationOverflow
import app.aaps.pump.ypsopump.protocol.ble.YpsoBleTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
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

/**
 * The radio between a driver and a [YpsoPumpEmulator], answering as the Android transport does: one operation at a
 * time, `NoCallback` after [callbackTimeoutMillis] when the pump does not answer, and then the link closed as
 * [GattLink.Abandoned]. Each GATT operation takes [frameMillis], as one frame does over the air.
 */
class YpsoEmulatorBleTransport(
    val pump: YpsoPumpEmulator = YpsoPumpEmulator(),
    private val aapsLogger: AAPSLogger? = null,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val callbackTimeoutMillis: Long = CALLBACK_TIMEOUT_MILLIS,
    private val frameMillis: Long = FRAME_MILLIS
) : YpsoBleTransport, PumpEmulatorControl {

    private val lock = Any()
    private val operations = Mutex()
    private val connects = Mutex()
    private var links = 0
    private var current: Link? = null
    private val _link = MutableStateFlow<GattLink>(GattLink.Closed)
    override val link: StateFlow<GattLink> = _link.asStateFlow()

    @Volatile private var outOfRange = false

    init {
        pump.onChange = { synchronized(lock) { current }?.wake?.trySend(Unit) }
    }

    private inner class Link(val number: Int, val readyAt: Long) {

        val notifications = YpsoCharacteristic.entries.associateWith { Channel<ByteArray>(NOTIFICATION_CAPACITY) }
        val enabled = mutableSetOf<YpsoCharacteristic>()
        val wake = Channel<Unit>(Channel.CONFLATED)
        var ticker: Job? = null
    }

    override suspend fun connect(address: String): GattConnect {
        if (!connects.tryLock()) return GattConnect.AlreadyOpen
        try {
            synchronized(lock) {
                if (current != null || _link.value == GattLink.Connecting) return GattConnect.AlreadyOpen
                if (!ADDRESS.matches(address)) return GattConnect.Refused
                if (!pump.isBonded(address)) return GattConnect.NotBonded
                _link.value = GattLink.Connecting
            }
            try {
                delay(frameMillis)
                if (outOfRange || address != pump.address) {
                    delay(callbackTimeoutMillis)
                    synchronized(lock) { if (_link.value == GattLink.Connecting) _link.value = GattLink.Closed }
                    return GattConnect.NoCallback(GattStep.CONNECTION)
                }
            } catch (e: CancellationException) {
                synchronized(lock) { if (_link.value == GattLink.Connecting) _link.value = GattLink.Closed }
                throw e
            }
            return synchronized(lock) {
                if (_link.value != GattLink.Connecting) return GattConnect.ClosedByCaller
                val opened = Link(++links, pump.now())
                current = opened
                pump.linkUp()
                opened.ticker = scope.launch { tick(opened) }
                _link.value = GattLink.Ready(opened.number)
                GattConnect.Ready(opened.number)
            }
        } finally {
            connects.unlock()
        }
    }

    override suspend fun read(characteristic: YpsoCharacteristic): GattRead =
        operate { opened ->
            when (val outcome = pump.read(characteristic, ::takeFault)) {
                is YpsoPumpEmulator.Outcome.Answered -> outcome.answer
                YpsoPumpEmulator.Outcome.Lost        -> lost(opened, "read of $characteristic")
            }
        } ?: GattRead.NoCallback

    override suspend fun write(characteristic: YpsoCharacteristic, value: ByteArray): GattWrite {
        val bytes = value.copyOf()
        return operate { opened ->
            when (val outcome = pump.write(characteristic, bytes, ::takeFault)) {
                is YpsoPumpEmulator.Outcome.Answered -> outcome.answer
                YpsoPumpEmulator.Outcome.Lost        -> lost(opened, "write to $characteristic")
            }
        } ?: GattWrite.NoCallback
    }

    override suspend fun enableNotifications(characteristic: YpsoCharacteristic): GattWrite {
        if (characteristic != YpsoCharacteristic.BOLUS_NOTIFICATION) return GattWrite.NoCallback
        return operate { opened ->
            if (!pump.isUnlocked()) return@operate GattWrite.Status(YpsoPumpEmulator.UNNAMED_REFUSAL)
            synchronized(lock) { opened.enabled += characteristic }
            GattWrite.Success
        } ?: GattWrite.NoCallback
    }

    override fun notifications(characteristic: YpsoCharacteristic): Flow<ByteArray> =
        synchronized(lock) { current?.notifications?.getValue(characteristic) }?.receiveAsFlow() ?: emptyFlow()

    /** Null when no callback comes. Once started, an operation runs to its answer or its timeout, as on Android. */
    private suspend fun <T : Any> operate(answer: suspend (Link) -> T?): T? = operations.withLock {
        val opened = synchronized(lock) { current } ?: return@withLock null
        withContext(NonCancellable) {
            delay(frameMillis)
            when {
                synchronized(lock) { current !== opened } -> null
                outOfRange                                -> lost(opened, "operation out of range")
                else                                      -> answer(opened)
            }
        }
    }

    private suspend fun <T> lost(opened: Link, what: String): T? {
        delay(callbackTimeoutMillis)
        aapsLogger?.debug(LTag.PUMPEMULATOR, "YpsoPump emulator: $what got no callback; link closed")
        synchronized(lock) { if (current === opened) closeLink(GattLink.Abandoned) }
        return null
    }

    /**
     * Sends each notification when it is due, to a phone that listens on the link that is up then. It waits for the
     * operation in flight, so the answer to a write goes out before what the write set off.
     */
    private suspend fun tick(opened: Link) {
        while (true) {
            val due = pump.takeDueNotifications()
            if (due.isNotEmpty()) operations.withLock {
                due.forEach { notification -> deliver(opened, notification) }
            }
            val wait = pump.nextEventAt()?.let { (it - pump.now()).coerceAtLeast(1) } ?: Long.MAX_VALUE
            withTimeoutOrNull(wait) { opened.wake.receive() }
        }
    }

    private fun deliver(opened: Link, notification: Notification) = synchronized(lock) {
        if (current !== opened || outOfRange || notification.dueAt < opened.readyAt) return
        if (YpsoCharacteristic.BOLUS_NOTIFICATION !in opened.enabled) return
        val channel = opened.notifications.getValue(YpsoCharacteristic.BOLUS_NOTIFICATION)
        val sent = channel.trySend(notification.value)
        if (sent.isFailure && !sent.isClosed) channel.close(NotificationOverflow(YpsoCharacteristic.BOLUS_NOTIFICATION))
    }

    private fun closeLink(next: GattLink) {
        current?.let { opened ->
            opened.ticker?.cancel()
            opened.notifications.values.forEach { it.close() }
        }
        current = null
        pump.linkDown()
        _link.value = next
    }

    override val adapter: BleAdapter = object : BleAdapter {
        override fun enable() = Unit
        override fun getDeviceName(address: String): String? = pump.name.takeIf { address == pump.address }
        override fun isDeviceBonded(address: String): Boolean = pump.isBonded(address)
        override fun createBond(address: String): Boolean = pump.bond(address)
        override fun removeBond(address: String) = pump.unbond(address)
    }

    override fun bondedDevices(): List<ScannedDevice> =
        listOfNotNull(ScannedDevice(pump.name, pump.address).takeIf { pump.isBonded(it.address) })

    override val scanner: BleScanner = object : BleScanner {
        private val found = MutableSharedFlow<ScannedDevice>(extraBufferCapacity = SCAN_BUFFER, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        override val scannedDevices: SharedFlow<ScannedDevice> = found
        private var advertising: Job? = null

        @Synchronized
        override fun startScan() {
            advertising?.cancel()
            advertising = scope.launch {
                while (true) {
                    if (!outOfRange && synchronized(lock) { current == null }) found.tryEmit(ScannedDevice(pump.name, pump.address, rssi = SCAN_RSSI))
                    delay(SCAN_INTERVAL_MILLIS)
                }
            }
        }

        @Synchronized
        override fun stopScan() {
            advertising?.cancel()
            advertising = null
        }
    }

    override val gatt: BleGatt = object : BleGatt {
        override fun connect(address: String): Boolean {
            if (connects.isLocked || synchronized(lock) { current != null }) return false
            scope.launch { this@YpsoEmulatorBleTransport.connect(address) }
            return true
        }

        override fun disconnect() = synchronized(lock) { if (current != null) closeLink(GattLink.Dropped(GATT_SUCCESS)) }
        override fun close() = synchronized(lock) { closeLink(GattLink.Closed) }
        override fun discoverServices() = Unit
        override fun findCharacteristics(): Boolean = synchronized(lock) { current != null }
        override fun enableNotifications() = Unit
        override fun writeCharacteristic(data: ByteArray) = Unit
    }

    private val _pairingState = MutableStateFlow(PairingState())
    override val pairingState: StateFlow<PairingState> = _pairingState

    override fun updatePairingState(state: PairingState) {
        _pairingState.value = state
    }

    override fun setListener(listener: BleTransportListener?) = Unit

    private val lostCommands = mutableListOf<EmulatedCommand>()
    private val lostAnswers = mutableListOf<EmulatedCommand>()

    private fun takeFault(command: EmulatedCommand): YpsoPumpEmulator.Fault? = synchronized(lostCommands) {
        when (command) {
            lostCommands.firstOrNull() -> YpsoPumpEmulator.Fault.LOSE_COMMAND.also { lostCommands.removeAt(0) }
            lostAnswers.firstOrNull()  -> YpsoPumpEmulator.Fault.LOSE_ANSWER.also { lostAnswers.removeAt(0) }
            else                       -> null
        }?.also { aapsLogger?.debug(LTag.PUMPEMULATOR, "YpsoPump emulator: fault $it fired for $command") }
    }

    override var speed: EmulatorSpeed
        get() = pump.speed
        set(value) {
            pump.speed = value
        }

    override fun breakLink(): Boolean {
        synchronized(lock) { if (current != null) closeLink(GattLink.Dropped(CONNECTION_TIMEOUT)) }
        return true
    }

    /** Out of range, a link that is up still reads ready, and every operation on it waits for a callback in vain. */
    override fun setOutOfRange(outOfRange: Boolean): Boolean {
        this.outOfRange = outOfRange
        return true
    }

    /** False for [EmulatedCommand.BASAL_PROFILE]: the pump takes no basal program over Bluetooth. */
    override fun loseCommand(command: EmulatedCommand): Boolean = addFault(lostCommands, command)

    /** False for [EmulatedCommand.BASAL_PROFILE]: the pump takes no basal program over Bluetooth. */
    override fun loseAnswer(command: EmulatedCommand): Boolean = addFault(lostAnswers, command)

    private fun addFault(faults: MutableList<EmulatedCommand>, command: EmulatedCommand): Boolean = synchronized(lostCommands) {
        if (command == EmulatedCommand.BASAL_PROFILE) false else faults.add(command)
    }

    /**
     * False for every alarm. Only the history rows of an empty battery, a missing and an empty cartridge were seen, not
     * what the pump's status and deliveries do at one; an occlusion, a low reservoir, a low battery and a long stop
     * were never seen at all.
     */
    override fun raise(alarm: EmulatedAlarm): Boolean = false

    /** False: how an occlusion ends a bolus, in status and in history, was never seen. */
    override fun stopNextBolusAt(units: Double): Boolean = false

    override fun shiftPumpClock(offsetMs: Long): Boolean = pump.driftClock(offsetMs)

    override fun bolusOnPump(units: Double): Boolean = pump.bolusOnPump(units)

    override fun suspendOnPump(suspended: Boolean): Boolean = pump.suspendOnPump(suspended)

    override fun programBasalOnPump(rates: List<Double>): Boolean = pump.programBasalOnPump(rates)

    /** Another YpsoPump, in range: a new serial, address and key, nothing running, not yet bonded. */
    override fun replaceWithNewPump(): Boolean {
        synchronized(lock) { if (current != null) closeLink(GattLink.Dropped(CONNECTION_TIMEOUT)) }
        pump.replaceWithNewPump()
        synchronized(lostCommands) {
            lostCommands.clear()
            lostAnswers.clear()
        }
        outOfRange = false
        return true
    }

    /** The pump restarts, as from storage mode: the link drops, and see [YpsoPumpEmulator.reboot]. */
    fun reboot() {
        synchronized(lock) { if (current != null) closeLink(GattLink.Dropped(CONNECTION_TIMEOUT)) }
        pump.reboot()
    }

    override fun state(): EmulatedPumpState = pump.state(linkUp = synchronized(lock) { current != null })

    /** The pump, not the radio: after the app start a new transport connects to it. */
    override fun saveState(): ByteArray = pump.saveState()

    companion object {

        /** As the Android transport's. */
        const val CALLBACK_TIMEOUT_MILLIS = 8_000L

        const val FRAME_MILLIS = 60L

        private const val GATT_SUCCESS = 0
        private const val CONNECTION_TIMEOUT = 8
        private const val SCAN_BUFFER = 64
        private const val SCAN_RSSI = -50
        private const val SCAN_INTERVAL_MILLIS = 1_000L
        private val ADDRESS = Regex("""[0-9A-F]{2}(:[0-9A-F]{2}){5}""")
    }
}
