package app.aaps.pump.ypsopump.emulator

import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.pump.emulator.EmulatedCommand
import app.aaps.core.interfaces.pump.emulator.EmulatedExtendedBolus
import app.aaps.core.interfaces.pump.emulator.EmulatedPumpState
import app.aaps.core.interfaces.pump.emulator.EmulatedTempBasal
import app.aaps.core.interfaces.pump.emulator.EmulatorSpeed
import app.aaps.core.interfaces.pump.emulator.PumpEmulators
import app.aaps.pump.ypsopump.protocol.BasalProgram
import app.aaps.pump.ypsopump.protocol.BolusBlock
import app.aaps.pump.ypsopump.protocol.CounterTail
import app.aaps.pump.ypsopump.protocol.HistoryRow
import app.aaps.pump.ypsopump.protocol.PumpMode
import app.aaps.pump.ypsopump.protocol.YpsoAccessPassword
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.ACCESS_PASSWORD
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.ALARM_COUNT
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.ALARM_INDEX
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.ALARM_VALUE
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.BASE_SERVICE_VERSION
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.BOLUS_NOTIFICATION
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.BOLUS_START_STOP
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.BOLUS_STATUS
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.CONTROL_SERVICE_VERSION
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.EVENT_COUNT
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.EVENT_INDEX
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.EVENT_VALUE
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.EXTENDED_READ
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.HISTORY_SERVICE_VERSION
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.MASTER_SOFTWARE_VERSION
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.SETTINGS_SERVICE_VERSION
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.SETTING_ID
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.SETTING_VALUE
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.SUPERVISOR_SOFTWARE_VERSION
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.SYSTEM_DATE
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.SYSTEM_HISTORY_COUNT
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.SYSTEM_HISTORY_INDEX
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.SYSTEM_HISTORY_VALUE
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.SYSTEM_STATUS
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.SYSTEM_TIME
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic.TEMP_BASAL_START_STOP
import app.aaps.pump.ypsopump.protocol.YpsoChecksum
import app.aaps.pump.ypsopump.protocol.YpsoDecoding
import app.aaps.pump.ypsopump.protocol.YpsoEncoding
import app.aaps.pump.ypsopump.protocol.YpsoEnvelope
import app.aaps.pump.ypsopump.protocol.YpsoFraming
import app.aaps.pump.ypsopump.protocol.YpsoSafeVariable
import app.aaps.pump.ypsopump.protocol.YpsoSettings
import app.aaps.pump.ypsopump.protocol.ble.GattRead
import app.aaps.pump.ypsopump.protocol.ble.GattWrite
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import java.security.SecureRandom
import java.time.Duration
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import kotlin.math.roundToInt
import kotlin.random.Random
import kotlin.random.asKotlinRandom

/**
 * An emulated YpsoPump: its registers, counters, programs, clock, history and running deliveries, and the rules by which
 * it acts on them. A driver reaches it only through [YpsoEmulatorBleTransport]. Its clock is the phone clock, read
 * from [clock]; it runs on between calls and catches up on each.
 */
class YpsoPumpEmulator internal constructor(
    private var d: PumpData,
    private val clock: () -> Long,
    private val zone: ZoneId,
    private val aapsLogger: AAPSLogger?
) {

    constructor(
        aapsLogger: AAPSLogger? = null,
        clock: () -> Long = System::currentTimeMillis,
        zone: ZoneId = ZoneId.systemDefault(),
        random: Random = SecureRandom().asKotlinRandom()
    ) : this(newPump(clock(), zone, random), clock, zone, aapsLogger)

    private val lock = Any()
    private var rules = PumpRules(d)

    init {
        logKey()
    }

    private fun logKey() {
        val key = d.key.joinToString("") { "%02x".format(it) }
        aapsLogger?.info(LTag.PUMPEMULATOR, "YpsoPump emulator: pump $ADVERTISED_NAME_PREFIX${d.serial} at ${d.address} has key $key")
    }

    /** Called, outside the pump's lock, after anything that may queue a notification or move the pump's next event. */
    @Volatile internal var onChange: () -> Unit = {}

    private inline fun <T> changing(block: () -> T): T =
        try {
            synchronized(lock, block)
        } finally {
            onChange()
        }

    /** Of the link that is up now. */
    private var passwordGiven = false
    private var pendingWrite: PendingWrite? = null

    private class PendingWrite(val characteristic: YpsoCharacteristic, val total: Int, val frames: MutableList<ByteArray>)

    /** The session key a driver imports. It changes only by [exchangeKey] or [replaceWithNewPump]. */
    val key: ByteArray get() = synchronized(lock) { d.key.copyOf() }
    val serial: String get() = synchronized(lock) { d.serial }
    val address: String get() = synchronized(lock) { d.address }
    val name: String get() = "$ADVERTISED_NAME_PREFIX$serial"

    var speed: EmulatorSpeed
        get() = synchronized(lock) { d.speed }
        set(value) = synchronized(lock) { d.speed = value }

    internal fun now(): Long = clock()

    internal fun isBonded(address: String): Boolean = synchronized(lock) { address == d.address && d.bonded }

    internal fun bond(address: String): Boolean = synchronized(lock) { (address == d.address).also { if (it) d.bonded = true } }

    internal fun unbond(address: String) = synchronized(lock) { if (address == d.address) d.bonded = false }

    internal fun linkUp() = synchronized(lock) {
        val now = clock()
        rules.settle(now)
        d.outbox.removeAll { it.dueAt <= now }
        passwordGiven = false
        pendingWrite = null
    }

    internal fun linkDown() = synchronized(lock) {
        passwordGiven = false
        pendingWrite = null
    }

    /** Notifications whose time has come, oldest first, whether or not a phone listens. */
    internal fun takeDueNotifications(): List<Notification> = synchronized(lock) {
        val now = clock()
        rules.settle(now)
        d.outbox.filter { it.dueAt <= now }.sortedBy { it.dueAt }.also { d.outbox.removeAll(it) }
    }

    /** When the pump next ends a delivery or sends a notification; null when nothing is due. */
    internal fun nextEventAt(): Long? = synchronized(lock) {
        listOfNotNull(d.outbox.minOfOrNull { it.dueAt }, d.fast?.endsAt, d.slow?.endsAt).minOrNull()
    }

    internal fun isUnlocked(): Boolean = synchronized(lock) { passwordGiven }

    internal enum class Fault { LOSE_COMMAND, LOSE_ANSWER }

    internal sealed interface Outcome<out T> {

        class Answered<T>(val answer: T) : Outcome<T>

        /** No callback reaches the phone. */
        data object Lost : Outcome<Nothing>
    }

    internal fun read(characteristic: YpsoCharacteristic, faults: (EmulatedCommand) -> Fault?): Outcome<GattRead> = synchronized(lock) {
        val now = clock()
        rules.settle(now)
        if (characteristic !in READABLE) return answered(READ_NOT_PERMITTED)
        if (!passwordGiven) return answered(UNNAMED_REFUSAL)
        VERSIONS[characteristic]?.let { return Outcome.Answered(GattRead.Value(Bodies.version(it))) }
        if (characteristic == EXTENDED_READ) {
            return d.extendedRead.removeFirstOrNull()?.let { Outcome.Answered(GattRead.Value(it)) } ?: answered(UNNAMED_REFUSAL)
        }
        if (!d.keyAccepted) return answered(KEY_NOT_ACCEPTED)
        val fault = if (characteristic == SYSTEM_STATUS || characteristic == BOLUS_STATUS) faults(EmulatedCommand.STATUS) else null
        if (fault == Fault.LOSE_COMMAND) return Outcome.Lost
        d.commands++
        val body = when (characteristic) {
            SYSTEM_STATUS        -> rules.systemStatus(now)
            BOLUS_STATUS         -> rules.bolusStatus(now)
            SETTING_ID           -> glb(d.settingSelector)
            SETTING_VALUE        -> settingValue(d.settingSelector) ?: return answered(INVALID_ID)
            SYSTEM_DATE          -> Bodies.date(rules.pumpClock(now).toLocalDate())
            SYSTEM_TIME          -> Bodies.time(rules.pumpClock(now).toLocalTime())
            EVENT_COUNT          -> glb(d.history.size.toLong())
            EVENT_INDEX          -> glb(d.eventIndex.toLong())
            EVENT_VALUE          -> {
                val row = rules.row(d.eventIndex) ?: return answered(UNNAMED_REFUSAL)
                Bodies.historyRow(row, d.eventIndex).also { d.eventIndex++ }
            }

            ALARM_COUNT          -> glb(PumpLimits.ALARM_RING_SIZE.toLong())
            ALARM_INDEX          -> glb(d.alarmIndex.toLong())
            ALARM_VALUE          -> {
                val row = rules.alarmRow(d.alarmIndex) ?: return answered(UNNAMED_REFUSAL)
                Bodies.historyRow(row, d.alarmIndex).also { d.alarmIndex++ }
            }

            SYSTEM_HISTORY_COUNT -> glb(PumpLimits.SYSTEM_RING_SIZE.toLong())
            SYSTEM_HISTORY_INDEX -> glb(d.systemHistoryIndex.toLong())
            SYSTEM_HISTORY_VALUE -> {
                val row = rules.systemRow(d.systemHistoryIndex) ?: return answered(UNNAMED_REFUSAL)
                Bodies.historyRow(row, d.systemHistoryIndex).also { d.systemHistoryIndex++ }
            }
            else                 -> return answered(READ_NOT_PERMITTED)
        }
        val first = respond(body)
        if (fault == Fault.LOSE_ANSWER) Outcome.Lost else Outcome.Answered(GattRead.Value(first))
    }

    private fun respond(body: ByteArray): ByteArray {
        d.readCounter++
        val sealed = (YpsoEnvelope.seal(d.key, body, CounterTail(d.rebootCounter, d.readCounter)) as YpsoEncoding.Ok).value
        val frames = (YpsoFraming.split(sealed) as YpsoEncoding.Ok).value
        d.extendedRead.clear()
        d.extendedRead.addAll(frames.drop(1))
        return frames.first()
    }

    private fun glb(value: Long): ByteArray = (YpsoSafeVariable.encode(value) as YpsoEncoding.Ok).value

    private fun settingValue(id: Long): ByteArray? = when (id) {
        YpsoSettings.ACTIVE_PROGRAM.toLong()                       -> glb(d.activeProgram.wire)
        in YpsoSettings.HOURLY_RATES.first.toLong()..YpsoSettings.HOURLY_RATES.last.toLong() -> {
            val hour = (id - YpsoSettings.HOURLY_RATES.first).toInt()
            glb(d.program(if (hour < HOURS) BasalProgram.A else BasalProgram.B)[hour % HOURS].toLong())
        }

        else                                                       -> null
    }

    internal fun write(characteristic: YpsoCharacteristic, frame: ByteArray, faults: (EmulatedCommand) -> Fault?): Outcome<GattWrite> = changing {
        val now = clock()
        rules.settle(now)
        if (characteristic !in WRITABLE) return written(WRITE_NOT_PERMITTED)
        if (characteristic == ACCESS_PASSWORD) {
            passwordGiven = (YpsoAccessPassword.forAddress(d.address) as YpsoEncoding.Ok).value.contentEquals(frame)
            return written(GATT_SUCCESS)
        }
        if (!passwordGiven) return written(UNNAMED_REFUSAL)
        val number = if (frame.isEmpty()) 0 else frame.u8(0) ushr 4
        val total = if (frame.isEmpty()) 0 else frame.u8(0) and 0x0F
        val pending = pendingWrite
        when {
            frame.size !in 2..YpsoFraming.FRAME_SIZE || total == 0 || number == 0 || number > total -> {
                pendingWrite = null
                return written(REASSEMBLY_ERROR)
            }

            number == 1                                                                            ->
                pendingWrite = PendingWrite(characteristic, total, mutableListOf(frame))

            pending == null || pending.characteristic != characteristic || pending.total != total || number != pending.frames.size + 1 -> {
                pendingWrite = null
                return written(REASSEMBLY_ERROR)
            }

            else                                                                                   -> pending.frames += frame
        }
        if (number < total) {
            if (frame.size == YpsoFraming.FRAME_SIZE) return written(GATT_SUCCESS)
            pendingWrite = null
            return written(REASSEMBLY_ERROR)
        }
        val message = (YpsoFraming.reassemble(pendingWrite!!.frames) as YpsoDecoding.Ok).value
        pendingWrite = null
        return command(now, characteristic, message, faults)
    }

    private fun command(now: Long, characteristic: YpsoCharacteristic, message: ByteArray, faults: (EmulatedCommand) -> Fault?): Outcome<GattWrite> {
        // An ATT refusal: the value is neither decrypted nor counted.
        if (characteristic == SETTING_VALUE) {
            d.commands++
            return written(INSUFFICIENT_AUTHORIZATION)
        }
        if (!d.keyAccepted) return written(KEY_NOT_ACCEPTED)
        val opened = when (val open = YpsoEnvelope.open(d.key, message)) {
            is YpsoDecoding.Ok             -> open.value
            YpsoDecoding.NotAuthentic,
            is YpsoDecoding.Malformed      -> return written(DECRYPTION_ERROR)

            is YpsoDecoding.NotUnderstood  -> return written(UNNAMED_REFUSAL)
        }
        val fault = commandOf(characteristic, opened.body)?.let(faults)
        if (fault == Fault.LOSE_COMMAND) return Outcome.Lost
        d.commands++
        val status = when {
            opened.tail.reboot != d.rebootCounter    -> UNNAMED_REFUSAL
            opened.tail.counter <= d.writeCounter    -> COUNTER_ERROR
            else                                     -> {
                d.writeCounter = opened.tail.counter
                carryOut(now, characteristic, opened.body)
            }
        }
        aapsLogger?.debug(LTag.PUMPEMULATOR, "YpsoPump emulator: write to $characteristic answered $status")
        return if (fault == Fault.LOSE_ANSWER) Outcome.Lost else written(status)
    }

    private fun commandOf(characteristic: YpsoCharacteristic, body: ByteArray): EmulatedCommand? = when (characteristic) {
        BOLUS_START_STOP      -> if (body.size != BOLUS_BODY_SIZE) null else {
            val cancel = body.u32(0) == 0L && body.u32(4) == 0L && body.u32(8) == 0L
            when (body.u8(12)) {
                BolusBlock.FAST.wire -> if (cancel) EmulatedCommand.BOLUS_STOP else EmulatedCommand.BOLUS_START
                BolusBlock.SLOW.wire -> if (cancel) EmulatedCommand.EXTENDED_BOLUS_STOP else EmulatedCommand.EXTENDED_BOLUS_START
                else                 -> null
            }
        }

        TEMP_BASAL_START_STOP -> if (body.size != TEMP_BASAL_BODY_SIZE) null
        else if (body.u32(8) == 0L || body.u32(0) == 100L) EmulatedCommand.TEMP_BASAL_STOP else EmulatedCommand.TEMP_BASAL_START

        else                  -> null
    }

    private fun carryOut(now: Long, characteristic: YpsoCharacteristic, body: ByteArray): Int =
        when (characteristic) {
            BOLUS_START_STOP      -> bolusCommand(now, body)
            TEMP_BASAL_START_STOP -> {
                if (body.size != TEMP_BASAL_BODY_SIZE) return DECRYPTION_ERROR
                val percent = decodeGlb(body.copyOfRange(0, 8)) ?: return UNNAMED_REFUSAL
                val minutes = decodeGlb(body.copyOfRange(8, 16)) ?: return UNNAMED_REFUSAL
                rules.tempBasal(now, percent, minutes)
            }

            SETTING_ID            -> selector(body, Long.MAX_VALUE) { d.settingSelector = it }
            EVENT_INDEX           -> selector(body, PumpLimits.EVENT_RING_SIZE.toLong()) { d.eventIndex = it.toInt() }
            ALARM_INDEX           -> selector(body, PumpLimits.ALARM_RING_SIZE.toLong()) { d.alarmIndex = it.toInt() }
            SYSTEM_HISTORY_INDEX  -> selector(body, PumpLimits.SYSTEM_RING_SIZE.toLong()) { d.systemHistoryIndex = it.toInt() }
            SYSTEM_DATE           -> {
                if (body.size != DATE_SIZE) return DECRYPTION_ERROR
                val year = body.u8(0) or (body.u8(1) shl 8)
                val date = calendar { LocalDate.of(year, body.u8(2), body.u8(3)) }?.takeIf { year in PumpLimits.YEARS } ?: return UNNAMED_REFUSAL
                rules.setDate(now, date)
                GATT_SUCCESS
            }

            SYSTEM_TIME           -> {
                if (body.size != TIME_SIZE) return DECRYPTION_ERROR
                val time = calendar { LocalTime.of(body.u8(0), body.u8(1), body.u8(2)) } ?: return UNNAMED_REFUSAL
                rules.setTime(now, time)
                GATT_SUCCESS
            }

            else                  -> UNNAMED_REFUSAL
        }

    private inline fun <T> calendar(value: () -> T): T? =
        try {
            value()
        } catch (e: DateTimeException) {
            null
        }

    private inline fun selector(body: ByteArray, size: Long, select: (Long) -> Unit): Int {
        if (body.size != YpsoSafeVariable.SIZE) return DECRYPTION_ERROR
        val value = decodeGlb(body) ?: return UNNAMED_REFUSAL
        if (value >= size) return UNNAMED_REFUSAL
        select(value)
        return GATT_SUCCESS
    }

    private fun decodeGlb(bytes: ByteArray): Long? = (YpsoSafeVariable.decode(bytes) as? YpsoDecoding.Ok)?.value

    private fun bolusCommand(now: Long, body: ByteArray): Int {
        if (body.size != BOLUS_BODY_SIZE) return DECRYPTION_ERROR
        val plain = (YpsoChecksum.strip(body, BOLUS_BODY_SIZE) as? YpsoDecoding.Ok)?.value ?: return UNNAMED_REFUSAL
        val total = plain.u32(0)
        val minutes = plain.u32(4)
        val immediate = plain.u32(8)
        val type = plain.u8(12)
        if (total == 0L && minutes == 0L && immediate == 0L) {
            val block = BolusBlock.entries.firstOrNull { it.wire == type } ?: return UNNAMED_REFUSAL
            return if (rules.cancelBolus(now, block)) GATT_SUCCESS else UNNAMED_REFUSAL
        }
        val kind = when (type) {
            BolusBlock.FAST.wire -> when {
                immediate == total                       -> return VALUE_INVALID
                immediate != 0L || minutes != 0L        -> return UNNAMED_REFUSAL
                total > PumpLimits.BOLUS_MAX_CENTI_UNITS -> return VALUE_INVALID
                else                                     -> BolusKind.STANDARD
            }

            BolusBlock.SLOW.wire -> when {
                minutes !in PumpLimits.EXTENDED_BOLUS_MIN_MINUTES.toLong()..PumpLimits.EXTENDED_BOLUS_MAX_MINUTES -> return UNNAMED_REFUSAL
                minutes % PumpLimits.EXTENDED_BOLUS_MINUTE_STEP != 0L                                    -> return UNNAMED_REFUSAL
                immediate >= total || !onStep(immediate)                                                 -> return UNNAMED_REFUSAL
                immediate == 0L                                                                          -> BolusKind.SQUARE
                else                                                                                     -> BolusKind.COMBINATION
            }

            else                 -> return UNNAMED_REFUSAL
        }
        if (total !in PumpLimits.BOLUS_STEP_CENTI_UNITS.toLong()..PumpLimits.BOLUS_MAX_CENTI_UNITS || !onStep(total)) return UNNAMED_REFUSAL
        rules.bolusRefusal(kind, total.toInt(), now)?.let { return it }
        rules.startBolus(now, kind, total.toInt(), if (kind == BolusKind.STANDARD) total.toInt() else immediate.toInt(), minutes.toInt(), notifies = true)
        return GATT_SUCCESS
    }

    private fun onStep(centiUnits: Long): Boolean = centiUnits % PumpLimits.BOLUS_STEP_CENTI_UNITS == 0L

    private fun answered(code: Int): Outcome<GattRead> = Outcome.Answered(GattRead.Status(code))

    private fun written(code: Int): Outcome<GattWrite> = Outcome.Answered(if (code == GATT_SUCCESS) GattWrite.Success else GattWrite.Status(code))

    /** The user gives a standard bolus on the pump's menu. It does not notify a phone. */
    fun bolusOnPump(units: Double): Boolean = changing {
        val now = clock()
        rules.settle(now)
        val centiUnits = (units * CENTI).roundToInt()
        if (centiUnits !in PumpLimits.BOLUS_STEP_CENTI_UNITS..PumpLimits.BOLUS_MAX_CENTI_UNITS || !onStep(centiUnits.toLong())) return false
        if (rules.bolusRefusal(BolusKind.STANDARD, centiUnits, now) != null) return false
        rules.startBolus(now, BolusKind.STANDARD, centiUnits, centiUnits, 0, notifies = false)
        true
    }

    /** The user gives a square bolus of [units] over [minutes] on the menu. It does not notify a phone. */
    fun squareBolusOnPump(units: Double, minutes: Int): Boolean = slowBolusOnPump(units, 0.0, minutes)

    /** The user gives a combination bolus on the menu: [immediate] at once, the rest of [units] over [minutes]. It does not notify a phone. */
    fun combinationBolusOnPump(units: Double, immediate: Double, minutes: Int): Boolean = slowBolusOnPump(units, immediate, minutes)

    private fun slowBolusOnPump(units: Double, immediate: Double, minutes: Int): Boolean = changing {
        val now = clock()
        rules.settle(now)
        val total = (units * CENTI).roundToInt()
        val first = (immediate * CENTI).roundToInt()
        if (total !in PumpLimits.BOLUS_STEP_CENTI_UNITS..PumpLimits.BOLUS_MAX_CENTI_UNITS || !onStep(total.toLong())) return false
        if (first !in 0 until total || !onStep(first.toLong())) return false
        if (minutes !in PumpLimits.EXTENDED_BOLUS_MIN_MINUTES..PumpLimits.EXTENDED_BOLUS_MAX_MINUTES || minutes % PumpLimits.EXTENDED_BOLUS_MINUTE_STEP != 0) return false
        val kind = if (first == 0) BolusKind.SQUARE else BolusKind.COMBINATION
        if (rules.bolusRefusal(kind, total, now) != null) return false
        rules.startBolus(now, kind, total, first, minutes, notifies = false)
        true
    }

    /**
     * The user starts a temporary basal on the menu, which offers 0–200 % in 10 % steps and 15-minute steps. False where
     * the menu or the pump refuses it: one already runs, or the pump is in Stop.
     */
    fun tempBasalOnPump(percent: Int, minutes: Int): Boolean = changing {
        val now = clock()
        rules.settle(now)
        val menu = percent in 0..MENU_TEMP_BASAL_MAX_PERCENT && percent % MENU_TEMP_BASAL_PERCENT_STEP == 0 && percent != 100 &&
            minutes in PumpLimits.TEMP_BASAL_MIN_MINUTES..PumpLimits.TEMP_BASAL_MAX_MINUTES && minutes % MENU_TEMP_BASAL_MINUTE_STEP == 0
        menu && rules.tempBasal(now, percent.toLong(), minutes.toLong()) == PumpRules.ACCEPTED
    }

    /** The user cancels the running temporary basal on the menu: its row ends with the minutes elapsed. False when none runs. */
    fun cancelTempBasalOnPump(): Boolean = changing {
        val now = clock()
        rules.settle(now)
        rules.cancelTempBasalOnMenu(now)
    }

    /** Stop ends every delivery; Run does not restore a temporary basal. Run fails while the insulin level is unknown. */
    fun suspendOnPump(suspended: Boolean): Boolean = changing {
        val now = clock()
        rules.settle(now)
        if (suspended) {
            rules.stop(now)
            true
        } else rules.run(now)
    }

    /**
     * The user sets the basal on the menu. Rates the inactive program holds are reached by switching to it, which the
     * menu refuses while a temporary basal runs; any other rates are typed into the active program.
     */
    fun programBasalOnPump(rates: List<Double>): Boolean = synchronized(lock) {
        val now = clock()
        rules.settle(now)
        if (rates.size != HOURS) return false
        val centi = rates.map(::menuRate)
        if (centi.any { it == null }) return false
        rules.programBasal(now, centi.map { it!! }.toIntArray())
        true
    }

    /** The user switches the basal program on the menu, which refuses while a temporary basal runs. */
    fun switchProgramOnPump(program: BasalProgram): Boolean = changing {
        val now = clock()
        rules.settle(now)
        rules.switchProgram(now, program)
    }

    /** The user types the rate of one hour of [program] on the menu. It writes no history row. */
    fun setHourlyRateOnPump(program: BasalProgram, hour: Int, units: Double): Boolean = changing {
        val now = clock()
        rules.settle(now)
        val centi = menuRate(units) ?: return false
        if (hour !in 0 until HOURS) return false
        d.program(program)[hour] = centi
        true
    }

    private fun menuRate(units: Double): Int? {
        val centi = units * CENTI
        if (centi < 0 || centi > PumpLimits.HOURLY_RATE_MAX_CENTI_UNITS_PER_HOUR || Math.abs(centi - Math.round(centi)) > RATE_TOLERANCE) return null
        return Math.round(centi).toInt()
    }

    /** The pump clock drifts [offsetMs] further from the phone clock. No row: nobody set it. */
    fun driftClock(offsetMs: Long): Boolean = changing {
        val now = clock()
        rules.settle(now)
        if (rules.pumpClock(now).plus(Duration.ofMillis(offsetMs)).year !in PumpLimits.YEARS) return false
        rules.driftClock(offsetMs)
        true
    }

    /** The user sets the pump clock to [wall] on the menu: the time, then the date, each writing its row if it changes. */
    fun setClockOnPump(wall: LocalDateTime): Boolean = changing {
        val now = clock()
        rules.settle(now)
        if (wall.year !in PumpLimits.YEARS) return false
        rules.setTime(now, wall.toLocalTime())
        rules.setDate(now, wall.toLocalDate())
        true
    }

    /**
     * The storage-mode restart: Stop, then a reboot. The reboot counter rises, the write counter resets, the read
     * counter restarts and the pump no longer knows its insulin level. History and its sequence are kept. It stands for
     * the user's setting of date and time as well, without which the pump answers nothing after a reboot.
     */
    fun reboot() = changing {
        val now = clock()
        rules.settle(now)
        rules.stop(now)
        d.rebootCounter++
        d.writeCounter = 0
        d.readCounter = 0
        d.reservoir = null
        d.extendedRead.clear()
    }

    /** A rewind and priming in Stop: the pump then knows its level again. False unless the pump is in Stop. */
    fun changeCartridge(units: Double): Boolean = synchronized(lock) {
        val now = clock()
        rules.settle(now)
        if (d.mode != PumpMode.STOPPED) return false
        rules.append(now, PumpRules.REWIND_FINISHED)
        rules.append(now, PumpRules.PRIMING_FINISHED)
        d.reservoir = units * CENTI
        true
    }

    /** Another app runs a key exchange: the pump answers under the new key, and the old one no longer authenticates. */
    fun exchangeKey(random: Random = SecureRandom().asKotlinRandom()): ByteArray = synchronized(lock) {
        d.key = random.nextBytes(YpsoEnvelope.KEY_SIZE)
        d.keyAccepted = true
        logKey()
        d.key.copyOf()
    }

    fun expireKey() = synchronized(lock) { d.keyAccepted = false }

    /** Another YpsoPump takes this one's place: a new serial, address and key, nothing running, and no bond. */
    fun replaceWithNewPump(random: Random = SecureRandom().asKotlinRandom()) = changing {
        val now = clock()
        rules.settle(now)
        val delivered = d.delivered
        val speed = d.speed
        d = newPump(now, zone, random)
        d.delivered.addAll(delivered)
        d.speed = speed
        rules = PumpRules(d)
        logKey()
    }

    fun state(linkUp: Boolean): EmulatedPumpState = synchronized(lock) {
        val now = clock()
        rules.settle(now)
        EmulatedPumpState(
            boluses = d.delivered.toList(),
            bolusRunning = d.fast != null,
            tempBasal = d.tempBasal?.let { EmulatedTempBasal(absolute = null, percent = it.percent) },
            suspended = d.mode == PumpMode.STOPPED,
            reservoir = rules.reservoirNow(now)?.let { it / CENTI.toDouble() },
            linkUp = linkUp,
            commands = d.commands,
            extendedBolus = d.slow?.let { EmulatedExtendedBolus((it.total - it.immediate) / CENTI.toDouble(), it.minutes) },
            // The pump shows bars; a percent would be the driver's conversion.
            battery = null,
            basal = d.program(d.activeProgram).map { it / CENTI.toDouble() }
        )
    }

    /** All the pump holds, with the bolus it is giving, for a test that kills the app. See [restore]. */
    fun saveState(): ByteArray = synchronized(lock) {
        rules.settle(clock())
        ByteArrayOutputStream().also { bytes -> ObjectOutputStream(bytes).use { it.writeObject(d) } }.toByteArray()
    }

    /** For tests of this module: sets up the pump as a test needs it. */
    internal fun configure(block: PumpData.(PumpRules) -> Unit) = changing {
        rules.settle(clock())
        d.block(rules)
    }

    internal fun <T> inspect(block: PumpData.(PumpRules) -> T): T = synchronized(lock) {
        rules.settle(clock())
        d.block(rules)
    }

    companion object {

        val KEY = PumpEmulators.Key<YpsoPumpEmulator>("ypsopump")

        const val ADVERTISED_NAME_PREFIX = "YpsoPump_"

        /** The pump that [saveState] saved, in a new process. What it was delivering went on by the clock. */
        fun restore(
            saved: ByteArray,
            aapsLogger: AAPSLogger? = null,
            clock: () -> Long = System::currentTimeMillis,
            zone: ZoneId = ZoneId.systemDefault()
        ): YpsoPumpEmulator {
            val data = ObjectInputStream(ByteArrayInputStream(saved)).use { it.readObject() as PumpData }
            return YpsoPumpEmulator(data, clock, zone, aapsLogger)
        }

        const val GATT_SUCCESS = 0
        const val READ_NOT_PERMITTED = 0x02
        const val WRITE_NOT_PERMITTED = 0x03
        const val INSUFFICIENT_AUTHORIZATION = 0x08

        /** ATT's "unlikely error": the answer to every refusal whose code on a real pump is not known. */
        const val UNNAMED_REFUSAL = PumpRules.UNNAMED_REFUSAL
        const val VALUE_INVALID = PumpRules.VALUE_INVALID
        const val INVALID_ID = 131
        const val DECRYPTION_ERROR = 138
        const val COUNTER_ERROR = 139
        const val KEY_NOT_ACCEPTED = 140
        const val REASSEMBLY_ERROR = 141

        private const val HOURS = 24
        private const val MENU_TEMP_BASAL_MAX_PERCENT = 200
        private const val MENU_TEMP_BASAL_PERCENT_STEP = 10
        private const val MENU_TEMP_BASAL_MINUTE_STEP = 15
        private const val RATE_TOLERANCE = 1e-6
        private const val BOLUS_BODY_SIZE = 13 + YpsoChecksum.SIZE
        private const val TEMP_BASAL_BODY_SIZE = 16
        private const val DATE_SIZE = 4
        private const val TIME_SIZE = 3

        private val VERSIONS = mapOf(
            MASTER_SOFTWARE_VERSION to "V05.00.52",
            SUPERVISOR_SOFTWARE_VERSION to "V05.00.52",
            CONTROL_SERVICE_VERSION to "1.3",
            BASE_SERVICE_VERSION to "1.1",
            SETTINGS_SERVICE_VERSION to "1.7",
            HISTORY_SERVICE_VERSION to "1.4"
        )

        private val READABLE: Set<YpsoCharacteristic> = VERSIONS.keys + setOf(
            SYSTEM_STATUS, BOLUS_STATUS, SETTING_ID, SETTING_VALUE, SYSTEM_DATE, SYSTEM_TIME, EVENT_COUNT, EVENT_INDEX, EVENT_VALUE,
            ALARM_COUNT, ALARM_INDEX, ALARM_VALUE, YpsoCharacteristic.SYSTEM_HISTORY_COUNT, SYSTEM_HISTORY_INDEX, SYSTEM_HISTORY_VALUE, EXTENDED_READ
        )

        private val WRITABLE: Set<YpsoCharacteristic> = setOf(
            ACCESS_PASSWORD, BOLUS_START_STOP, TEMP_BASAL_START_STOP, SETTING_ID, SETTING_VALUE, SYSTEM_DATE, SYSTEM_TIME, EVENT_INDEX,
            ALARM_INDEX, SYSTEM_HISTORY_INDEX
        )

        /** A pump in use: running program A with nothing running, a known level, counters well past their start, a full ring. */
        private fun newPump(now: Long, zone: ZoneId, random: Random): PumpData {
            val serialNumber = SERIAL_BASE + random.nextInt(SERIAL_SPAN)
            val offset = serialNumber - SERIAL_BASE
            val wall = LocalDateTime.ofInstant(Instant.ofEpochMilli(now), zone)
            val nextSequence = 10_000L + random.nextInt(50_000)
            // The random draws stay in the order the arguments had them, so a seed gives the same pump as before.
            val key = random.nextBytes(YpsoEnvelope.KEY_SIZE)
            val rebootCounter = 1L + random.nextInt(50)
            val readCounter = 1L + random.nextInt(1_000_000)
            val writeCounter = 1L + random.nextInt(1_000_000)
            val history = PastHistory.rows(wall, nextSequence - 1, random)
            val notificationCounter = random.nextInt(256)
            val (alarms, systemHistory) = PastHistory.rings(history)
            return PumpData(
                serial = serialNumber.toString(),
                address = "EC:2A:F0:%02X:%02X:%02X".format(offset ushr 16, (offset ushr 8) and 0xFF, offset and 0xFF),
                key = key,
                keyAccepted = true,
                bonded = false,
                rebootCounter = rebootCounter,
                readCounter = readCounter,
                writeCounter = writeCounter,
                mode = PumpMode.RUNNING,
                reservoir = 16_000.0,
                batteryBars = 3,
                programA = IntArray(HOURS) { 100 },
                programB = IntArray(HOURS) { 50 },
                activeProgram = BasalProgram.A,
                pumpAtAnchor = Duration.between(HistoryRow.PUMP_EPOCH, wall).toMillis(),
                phoneAtAnchor = now,
                pumpDay = wall.toLocalDate().toEpochDay(),
                history = history,
                alarmHistory = alarms,
                systemHistory = systemHistory,
                nextSequence = nextSequence,
                eventIndex = 0,
                settingSelector = 0,
                alarmIndex = 0,
                systemHistoryIndex = 0,
                fast = null,
                slow = null,
                tempBasal = null,
                fastEnded = null,
                settledAt = now,
                notificationCounter = notificationCounter,
                delivered = ArrayList(),
                commands = 0,
                extendedRead = ArrayList(),
                speed = EmulatorSpeed.REAL,
                outbox = ArrayList()
            )
        }

        private const val SERIAL_BASE = 10_000_000
        private const val SERIAL_SPAN = 1_000_000
    }
}
