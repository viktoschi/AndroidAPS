package app.aaps.pump.ypsopump.driver

import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.pump.ypsopump.basal.ScheduleRead
import app.aaps.pump.ypsopump.basal.YpsoBasal
import app.aaps.pump.ypsopump.basal.YpsoScheduleReader
import app.aaps.pump.ypsopump.history.HistoryOutcome
import app.aaps.pump.ypsopump.history.HistoryPump
import app.aaps.pump.ypsopump.history.HistoryScan
import app.aaps.pump.ypsopump.history.PumpClockReading
import app.aaps.pump.ypsopump.history.RingRead
import app.aaps.pump.ypsopump.protocol.HistoryRing
import app.aaps.pump.ypsopump.protocol.HistoryRow
import app.aaps.pump.ypsopump.history.ScanFrom
import app.aaps.pump.ypsopump.history.ScanLimits
import app.aaps.pump.ypsopump.history.YpsoHistoryScanner
import app.aaps.pump.ypsopump.history.YpsoHistorySync
import app.aaps.pump.ypsopump.history.YpsoRingScanner
import app.aaps.pump.ypsopump.link.EncryptedRead
import app.aaps.pump.ypsopump.link.EncryptedWrite
import app.aaps.pump.ypsopump.link.KeyCheck
import app.aaps.pump.ypsopump.link.LinkOpen
import app.aaps.pump.ypsopump.link.StatusRead
import app.aaps.pump.ypsopump.link.YpsoLink
import app.aaps.pump.ypsopump.protocol.BolusStatus
import app.aaps.pump.ypsopump.protocol.FirmwareVersion
import app.aaps.pump.ypsopump.protocol.PumpMode
import app.aaps.pump.ypsopump.protocol.Reservoir
import app.aaps.pump.ypsopump.protocol.SystemStatus
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic
import app.aaps.pump.ypsopump.protocol.YpsoClock
import app.aaps.pump.ypsopump.protocol.YpsoDecoding
import app.aaps.pump.ypsopump.protocol.YpsoEncoding
import app.aaps.pump.ypsopump.protocol.YpsoStatus
import app.aaps.pump.ypsopump.protocol.ble.YpsoBleTransport
import app.aaps.pump.ypsopump.session.YpsoSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.coroutines.CoroutineContext
import kotlin.math.abs

/** What the user is told, as a notification. */
interface YpsoAlerts {

    fun keyRejected()

    fun bondLost()

    fun unsupported(reason: String)

    fun notReachedOnRemoval()
}

/** A status read and the phone time it was taken. */
class YpsoReading(val status: SystemStatus, val at: Long) {

    /** The pump gives no insulin in Stop, at 0 U, nor while it does not know its insulin level. */
    val delivering: Boolean get() = status.mode == PumpMode.RUNNING && (status.reservoir as? Reservoir.Level)?.let { it.centiUnits > 0 } == true
}

enum class YpsoProblem { BOND_LOST, KEY_REJECTED, UNSUPPORTED }

sealed interface KeyOffer {

    data object Pending : KeyOffer

    data object NoPump : KeyOffer

    /** The key the pump rejected; only a different one clears that. */
    data object RejectedKey : KeyOffer

    data object AlreadyInstalled : KeyOffer
}

/**
 * The YpsoPump as AAPS sees it between command queue calls: which pump, whether its key works, and the last status
 * read. Holds nothing it did not load from storage or read from the pump since [start]. Connecting runs on a scope
 * of its own, created by [start] and cancelled by [stop].
 */
class YpsoPumpDriver(
    transport: YpsoBleTransport,
    private val session: YpsoSession,
    private val alerts: YpsoAlerts,
    private val aapsLogger: AAPSLogger,
    private val connectContext: CoroutineContext,
    private val elapsed: () -> Long,
    private val wallClock: () -> Long,
    scanLimits: ScanLimits = ScanLimits()
) {

    private val link = YpsoLink(transport, session, aapsLogger, elapsed)
    private val scanner = YpsoHistoryScanner(link, session, wallClock, elapsed, scanLimits)
    private val ringScanner = YpsoRingScanner(link, session)
    private val scheduleReader = YpsoScheduleReader(link, session, wallClock, elapsed)

    /** The pump's basal schedule as read from it since [start]. */
    val basal = YpsoBasal({ session.rebootCounter }, wallClock, elapsed)

    // Guards address, pendingKey, offers, connecting, connectScope, forgets and every change of reading and problem: they are
    // used from the UI thread, the command queue's thread and the connect scope.
    private val lock = Any()
    private var connectScope: CoroutineScope? = null
    private var connecting: Job? = null
    private var pendingKey: ByteArray? = null
    private val pumpAddress = MutableStateFlow<String?>(null)
    private var forgets = 0
    private var offers = 0L
    private var statusRebootCounter: Long? = null

    val address: String? get() = pumpAddress.value

    /** The pump this driver was started for. */
    val paired: StateFlow<String?> = pumpAddress.asStateFlow()

    private val _firmware = MutableStateFlow<FirmwareVersion?>(null)

    /** As read at the last connection since [start]. */
    val firmware: StateFlow<FirmwareVersion?> = _firmware.asStateFlow()

    private val _reading = MutableStateFlow<YpsoReading?>(null)
    val reading: StateFlow<YpsoReading?> = _reading.asStateFlow()

    private val _problem = MutableStateFlow<YpsoProblem?>(null)
    val problem: StateFlow<YpsoProblem?> = _problem.asStateFlow()

    fun start(pumpAddress: String?) = synchronized(lock) {
        stop()
        val pump = pumpAddress?.takeIf { it.isNotEmpty() } ?: return
        connectScope = CoroutineScope(SupervisorJob() + connectContext)
        session.load(pump)
        if (session.keyRejected) _problem.value = YpsoProblem.KEY_REJECTED
        this.pumpAddress.value = pump
    }

    fun stop() = synchronized(lock) {
        connectScope?.cancel()
        connectScope = null
        connecting = null
        link.close()
        session.forget()
        dropOfferedKey()
        pumpAddress.value = null
        statusRebootCounter = null
        basal.reset()
        _firmware.value = null
        _reading.value = null
        _problem.value = null
    }

    /** A pump whose key the pump rejected is not configured: nothing is tried until a different key is verified. */
    val isConfigured: Boolean get() = synchronized(lock) { pumpAddress.value != null && (pendingKey != null || hasKey) }

    val hasKey: Boolean get() = session.hasKey && !session.keyRejected

    val isConnected: Boolean get() = link.isReady

    val isConnecting: Boolean get() = synchronized(lock) { connecting?.isActive == true }

    fun connect() = synchronized(lock) {
        val target = pumpAddress.value ?: return
        val scope = connectScope ?: return
        if (!isConfigured || link.isReady || isConnecting) return
        val offer = offers
        connecting = scope.launch {
            val result = link.open(target)
            synchronized(lock) { if (connectScope === scope) opened(result, offer) }
        }
    }

    private fun opened(result: LinkOpen, offer: Long) {
        when (result) {
            is LinkOpen.Ready       -> {
                _firmware.value = result.firmware
                if (_problem.value != YpsoProblem.KEY_REJECTED) _problem.value = null
            }

            LinkOpen.NotBonded      -> raise(YpsoProblem.BOND_LOST) { alerts.bondLost() }
            LinkOpen.KeyRejected    -> {
                if (offers == offer) dropOfferedKey()
                keyRejected()
            }

            is LinkOpen.Unsupported -> raise(YpsoProblem.UNSUPPORTED) { alerts.unsupported(result.reason) }
            is LinkOpen.Failed      -> Unit
        }
    }

    private inline fun raise(problem: YpsoProblem, alert: () -> Unit) = synchronized(lock) {
        if (_problem.value != problem) alert()
        _problem.value = problem
    }

    fun disconnect() {
        synchronized(lock) {
            connecting?.cancel()
            connecting = null
        }
        link.close()
    }

    private fun keyRejected() {
        raise(YpsoProblem.KEY_REJECTED) { alerts.keyRejected() }
    }

    /** A reading that ends after a [stop] is not kept: it may be of a pump forgotten since. */
    suspend fun readStatus(): StatusRead {
        val started = synchronized(lock) { connectScope?.takeIf { hasKey } } ?: return StatusRead.NotRead("no usable key")
        val read = link.readStatus()
        val at = wallClock()
        synchronized(lock) {
            if (connectScope !== started) return read
            when (read) {
                is StatusRead.Read      -> {
                    if (read.rebooted) aapsLogger.info(LTag.PUMP, "YpsoPump restarted; earlier readings dropped")
                    _reading.value = YpsoReading(read.status, at)
                    statusRebootCounter = session.rebootCounter
                    basal.statusRead(read.status)
                }

                StatusRead.KeyRejected  -> keyRejected()
                StatusRead.NotConnected,
                is StatusRead.NotRead   -> Unit
            }
        }
        return read
    }

    /** Holds [candidate] for [verifyKey]. A key is offered for the paired pump only. */
    fun offerKey(candidate: ByteArray): KeyOffer = synchronized(lock) {
        val pump = pumpAddress.value ?: return KeyOffer.NoPump
        if (session.isRejectedKey(pump, candidate)) return KeyOffer.RejectedKey
        if (session.isKey(candidate) && !session.keyRejected) return KeyOffer.AlreadyInstalled
        dropOfferedKey()
        pendingKey = candidate.copyOf()
        offers++
        KeyOffer.Pending
    }

    /** Names the key offered now, for [verifyKey] and [dropOfferedKey]; null when none is. */
    val offered: Long? get() = synchronized(lock) { offers.takeIf { pendingKey != null } }

    /** Drops the offered key if it is still the one [offer] names. */
    fun dropOfferedKey(offer: Long) = synchronized(lock) {
        if (offers == offer) dropOfferedKey()
    }

    private fun dropOfferedKey() {
        pendingKey?.fill(0)
        pendingKey = null
    }

    /**
     * Run by the command queue on a link it opened, for the key [offer] names and no other. The key is installed only
     * when the pump answered under it. A check that ends after a [stop] leaves no key in memory.
     */
    suspend fun verifyKey(offer: Long): KeyCheck {
        val start = synchronized(lock) {
            val pump = pumpAddress.value ?: return KeyCheck.NotChecked("no pump")
            val offered = pendingKey ?: return KeyCheck.NotChecked("no key offered")
            if (offers != offer) return KeyCheck.NotChecked("another key was offered since")
            CheckStart(pump, offered, offered.copyOf(), connectScope, forgets)
        }
        val check = try {
            link.checkKey(start.pump, start.candidate)
        } finally {
            start.candidate.fill(0)
        }
        synchronized(lock) {
            if (forgets != start.forgets) {
                if (check is KeyCheck.Verified) session.erase()
                return KeyCheck.NotChecked("the pump was removed during the check")
            }
            if (pendingKey === start.offered) dropOfferedKey()
            if (connectScope !== start.scope) {
                if (connectScope == null) session.forget()
                else if (check is KeyCheck.Verified && pumpAddress.value == start.pump && hasKey && _problem.value == YpsoProblem.KEY_REJECTED) _problem.value = null
                return check
            }
            if (check is KeyCheck.Verified && pumpAddress.value == start.pump) {
                _problem.value = null
                _reading.value = YpsoReading(check.status, wallClock())
                statusRebootCounter = session.rebootCounter
            }
        }
        return check
    }

    /**
     * Run by the command queue on a link it opened. What [sync] records and imports is bound to the key it began with:
     * a [stop], and so a [forgetPump], or a change of key during the read ends it without recording anything more.
     */
    suspend fun readHistory(serial: String, sync: YpsoHistorySync, fastIdle: Boolean? = null): HistoryOutcome {
        val (began, scope) = synchronized(lock) {
            val scope = connectScope
            if (scope == null || !hasKey) return HistoryOutcome.NotRead("no usable key")
            session.keyGeneration to scope
        }
        return sync.read(serial, fastIdle, object : HistoryPump {
            override suspend fun scan(from: ScanFrom): HistoryScan = scanner.scan(from).also {
                if (it == HistoryScan.KeyRejected) synchronized(lock) { if (connectScope === scope) keyRejected() }
            }

            override fun recorded(newRows: List<HistoryRow>, clock: PumpClockReading, rowsLost: Boolean) {
                whileCurrent { basal.scanned(newRows, clock, rowsLost) }
            }

            override val current: Boolean get() = synchronized(lock) { isCurrent(began) }

            override fun <T> whileCurrent(block: () -> T): T? = synchronized(lock) { if (isCurrent(began)) block() else null }

            override val linkUp: Boolean get() = link.isReady

            override val restartSeen: Boolean get() = session.restartSeen

            override val statusRebootCounter: Long? get() = synchronized(lock) { this@YpsoPumpDriver.statusRebootCounter.takeIf { isCurrent(began) } }

            override suspend fun acknowledgeRestart(rebootCounter: Long): Boolean =
                current && link.acknowledgeRestart(rebootCounter).also { if (it) aapsLogger.info(LTag.PUMP, "YpsoPump restart $rebootCounter acknowledged") }

            override suspend fun bolusStatus(): BolusStatus? = readBolusStatus()
        })
    }

    /** Read now on the link the queue opened; null when it could not be read. */
    suspend fun readBolusStatus(): BolusStatus? {
        val started = synchronized(lock) { connectScope }
        val read = link.read(YpsoCharacteristic.BOLUS_STATUS)
        if (read == EncryptedRead.KeyRejected) synchronized(lock) { if (connectScope === started) keyRejected() }
        return (read as? EncryptedRead.Body)?.let { (YpsoStatus.decodeBolusStatus(it.body) as? YpsoDecoding.Ok)?.value }
    }

    /**
     * Sets the pump's wall clock to the phone's wall clock, time first and then date, both without a checksum, when no
     * bolus or temporary basal runs. Does nothing when the pump is already within [CLOCK_TOLERANCE_MILLIS]. The clock
     * is read back before the outcome is [ClockSyncOutcome.Synced].
     */
    suspend fun syncClock(): ClockSyncOutcome {
        val start = beginCommand() ?: return ClockSyncOutcome.Refused(ClockSyncRefusal.NoPump)
        val status = when (val read = readStatus()) {
            is StatusRead.Read -> read.status
            else               -> return ClockSyncOutcome.NotRead("status: $read")
        }
        val bolus = readBolusStatus() ?: return ClockSyncOutcome.NotRead("bolus status")
        if (!isCurrent(start)) return ClockSyncOutcome.Abandoned
        when {
            session.restartSeen                                       -> return ClockSyncOutcome.Refused(ClockSyncRefusal.RestartNotAcknowledged)
            bolus.fast.state.active || bolus.slow.state.active -> return ClockSyncOutcome.Refused(ClockSyncRefusal.DeliveryRunning)
            status.tempBasalMinutesRemaining > 0 || status.tempBasalPercent != 100L -> return ClockSyncOutcome.Refused(ClockSyncRefusal.DeliveryRunning)
        }
        val phoneWall = LocalDateTime.ofInstant(Instant.ofEpochMilli(wallClock()), ZoneId.systemDefault()).withNano(0)
        val pumpWall = readPumpClock() ?: return ClockSyncOutcome.NotRead("pump clock")
        if (abs(Duration.between(phoneWall, pumpWall).toMillis()) <= CLOCK_TOLERANCE_MILLIS) return ClockSyncOutcome.AlreadyRight
        val timeBody = (YpsoClock.encodeTime(phoneWall.toLocalTime()) as? YpsoEncoding.Ok)?.value ?: return ClockSyncOutcome.Failed("time out of range")
        when (val written = writeCommand(start, YpsoCharacteristic.SYSTEM_TIME, timeBody)) {
            EncryptedWrite.Accepted       -> Unit
            is EncryptedWrite.Unknown,
            EncryptedWrite.KeyRejected    -> return ClockSyncOutcome.Unknown("time: $written")
            else                          -> return ClockSyncOutcome.Failed("time: $written")
        }
        if (!isCurrent(start)) return ClockSyncOutcome.Unknown("time written, driver changed before date")
        val dateBody = (YpsoClock.encodeDate(phoneWall.toLocalDate()) as? YpsoEncoding.Ok)?.value ?: return ClockSyncOutcome.Unknown("time written, date out of range")
        when (val written = writeCommand(start, YpsoCharacteristic.SYSTEM_DATE, dateBody)) {
            EncryptedWrite.Accepted       -> Unit
            is EncryptedWrite.Unknown,
            EncryptedWrite.KeyRejected    -> return ClockSyncOutcome.Unknown("date: $written")
            else                          -> return ClockSyncOutcome.Unknown("time written, date: $written")
        }
        val readBack = readPumpClock() ?: return ClockSyncOutcome.Unknown("clock written but not read back")
        if (abs(Duration.between(phoneWall, readBack).toMillis()) > VERIFY_TOLERANCE_MILLIS) return ClockSyncOutcome.Unknown("clock reads $readBack after writing $phoneWall")
        return ClockSyncOutcome.Synced(phoneWall)
    }

    private suspend fun readPumpClock(): LocalDateTime? {
        val date = readClockPart(YpsoCharacteristic.SYSTEM_DATE, YpsoClock::decodeDate) ?: return null
        val time = readClockPart(YpsoCharacteristic.SYSTEM_TIME, YpsoClock::decodeTime) ?: return null
        // The date can roll over between the two reads: read it again while the time is in the day's first two seconds.
        val currentDate = if (time.hour == 0 && time.minute == 0 && time.second < 2) {
            readClockPart(YpsoCharacteristic.SYSTEM_DATE, YpsoClock::decodeDate) ?: return null
        } else date
        return currentDate.atTime(time)
    }

    private suspend fun <T> readClockPart(characteristic: YpsoCharacteristic, decode: (ByteArray) -> YpsoDecoding<T>): T? {
        val started = synchronized(lock) { connectScope }
        val read = link.read(characteristic)
        if (read == EncryptedRead.KeyRejected) synchronized(lock) { if (connectScope === started) keyRejected() }
        return (read as? EncryptedRead.Body)?.let { (decode(it.body) as? YpsoDecoding.Ok)?.value }
    }

    /** Reads up to [maxRows] newest rows of [ring] on the link the queue opened. */
    suspend fun readRing(ring: HistoryRing, maxRows: Int): RingRead {
        val started = synchronized(lock) {
            val scope = connectScope ?: return RingRead.NotConnected
            if (!hasKey) return RingRead.NotConnected
            scope
        }
        val read = ringScanner.read(ring, maxRows)
        synchronized(lock) {
            if (read == RingRead.KeyRejected && connectScope === started) keyRejected()
        }
        return read
    }

    /**
     * Run by the command queue on a link it opened. What it finds is kept only while the key it began with is still
     * the one in use, or was rejected by the pump during the read; a read that does not end in [ScheduleRead.Read]
     * leaves the schedule held before, no longer confirmed.
     */
    suspend fun readSchedule(): ScheduleRead {
        val started = synchronized(lock) {
            val scope = connectScope ?: return ScheduleRead.NotRead("the driver is stopped")
            if (!hasKey) return ScheduleRead.NotRead("no usable key").also { basal.notTried() }
            ScheduleStart(scope, session.keyGeneration, basal.begin())
        }
        val read = try {
            scheduleReader.read()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            aapsLogger.error(LTag.PUMP, "YpsoPump schedule read failed", e)
            ScheduleRead.NotRead("failed: ${e.javaClass.simpleName}")
        }
        synchronized(lock) {
            val rejected = connectScope === started.scope && session.keyRejected
            if (!isCurrent(started.keyGeneration) && !rejected) return ScheduleRead.Abandoned
            if (rejected) keyRejected()
            basal.finished(read, started.trigger)
        }
        aapsLogger.info(LTag.PUMP, "YpsoPump schedule read: $read")
        return read
    }

    private fun isCurrent(keyGeneration: Long): Boolean = session.keyGeneration == keyGeneration

    /**
     * Taken when a delivery command begins: it may go on only while [isCurrent] holds, that is with the same start of
     * the driver, the same pump and the same key. Null when there is no usable key.
     */
    fun beginCommand(): CommandStart? = synchronized(lock) {
        val scope = connectScope ?: return null
        if (!hasKey) return null
        CommandStart(scope, session.keyGeneration, forgets)
    }

    fun isCurrent(start: CommandStart): Boolean = synchronized(lock) {
        connectScope === start.scope && session.keyGeneration == start.keyGeneration && forgets == start.forgets
    }

    /** A therapy command, sent once on the link the queue opened, while [start] is current. */
    suspend fun writeCommand(start: CommandStart, characteristic: YpsoCharacteristic, body: ByteArray): EncryptedWrite {
        if (!isCurrent(start)) return EncryptedWrite.NotSent("the driver changed since the command began")
        val written = link.write(characteristic, body)
        synchronized(lock) { if (connectScope === start.scope && session.keyRejected) keyRejected() }
        return written
    }

    /** A restart of the pump that nobody has acknowledged: no command write goes out until one is. */
    val restartSeen: Boolean get() = session.restartSeen

    companion object {

        /** A pump clock no further than this from the phone's wall clock needs no write. */
        const val CLOCK_TOLERANCE_MILLIS = 60_000L

        /** How far the clock may read from the written time after the two writes. */
        const val VERIFY_TOLERANCE_MILLIS = 120_000L
    }

    /** Forgets the pump: link, key, counters and readings. True when its storage was erased. */
    fun forgetPump(): Boolean = synchronized(lock) {
        forgets++
        disconnect()
        val erased = session.erase()
        stop()
        erased
    }
}

class CommandStart internal constructor(internal val scope: CoroutineScope, internal val keyGeneration: Long, internal val forgets: Int)

private class ScheduleStart(val scope: CoroutineScope, val keyGeneration: Long, val trigger: Long)

private class CheckStart(val pump: String, val offered: ByteArray, val candidate: ByteArray, val scope: CoroutineScope?, val forgets: Int)
