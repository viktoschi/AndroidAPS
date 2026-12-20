package app.aaps.pump.ypsopump.basal

import app.aaps.pump.ypsopump.history.PumpClockReading
import app.aaps.pump.ypsopump.protocol.BasalProgram
import app.aaps.pump.ypsopump.protocol.HistoryRow
import app.aaps.pump.ypsopump.protocol.PumpMode
import app.aaps.pump.ypsopump.protocol.Reservoir
import app.aaps.pump.ypsopump.protocol.SystemStatus
import app.aaps.pump.ypsopump.protocol.YpsoLimits
import java.time.Duration
import java.time.LocalDateTime
import kotlin.math.abs

/** The schedule the driver holds. [confirmed]: read whole, and nothing since shows that the pump changed it. */
data class HeldSchedule(val schedule: PumpSchedule, val confirmed: Boolean)

/**
 * Whether the pump runs an AAPS profile, and if not, why the driver cannot say so. The pump gives its rates by its own
 * clock, so the hours compared are the pump's: a pump clock that is off is told to the user and changes nothing here.
 */
sealed interface ProfileCheck {

    data object Set : ProfileCheck

    /** No schedule was read from this pump since the driver started. */
    data object NotRead : ProfileCheck

    /** A schedule is held, but the pump may have changed it since. */
    data object NotConfirmed : ProfileCheck

    /** The pump's [program] gives other rates than the profile in [hours] of its clock. */
    data class Differs(val program: BasalProgram, val hours: List<Int>) : ProfileCheck

    /** The profile asks for a basal the pump cannot hold, so no schedule read from it can match. */
    data class Unfit(val reason: UnfitProfile) : ProfileCheck
}

/** Why the pump cannot hold a profile's basal. Rates are in U/h of the pump's insulin. */
sealed interface UnfitProfile {

    /** The first block does not start at 00:00. */
    data object NotFromMidnight : UnfitProfile

    /** The rate changes at these seconds of the day, which are not full hours. */
    data class OffTheHour(val secondsOfDay: List<Int>) : UnfitProfile

    /** Rates below 0 or above the highest the driver reads from the pump. */
    data class OutOfRange(val rates: List<Double>) : UnfitProfile
}

/**
 * The basal schedule read from the pump, in pump units, and the pump clock it runs by. Nothing here is taken from the
 * AAPS profile, which is only compared with it. A schedule read is [wanted] from the start, and again when the pump
 * restarted, history shows a program change, or a status read shows a rate the held schedule does not explain. A read
 * that failed, and a schedule that differs from the profile, are read again at the growing intervals of [waitBefore].
 */
class YpsoBasal(private val rebootCounter: () -> Long?, private val now: () -> Long = System::currentTimeMillis, private val elapsed: () -> Long) {

    private val lock = Any()
    private var held: HeldSchedule? = null
    private var clock: PumpClockReading? = null
    private var triggers = 0L
    private var wantedFlag = true
    private var doubted: Pair<BasalProgram, List<Int>>? = null
    private val unexplained = mutableSetOf<Triple<Int, Long, Long>>()
    private var triedUnder: Long? = null
    private var failures = 0
    private var failedAt = 0L
    private var recheckOf: Triple<BasalProgram, List<Int>, List<Double>>? = null
    private var rechecks = 0
    private var recheckedAt = 0L
    private var lastAsked: List<Double>? = null
    private var askedAt = 0L

    /** A new start, or another pump: nothing held is still known. */
    fun reset() = synchronized(lock) {
        held = null
        clock = null
        doubted = null
        unexplained.clear()
        triedUnder = null
        failures = 0
        recheckOf = null
        rechecks = 0
        recheckedAt = 0
        want()
    }

    /** As held now; a schedule read under another reboot counter than the pump's is no longer confirmed. */
    val schedule: HeldSchedule? get() = synchronized(lock) { current() }

    private fun current(): HeldSchedule? = held?.let { if (it.confirmed && restartedSince(it)) it.copy(confirmed = false) else it }

    private fun restartedSince(held: HeldSchedule): Boolean = held.schedule.rebootCounter != rebootCounter()

    /** A restart wants one read; a read that fails after it is retried as any failed read is. */
    val wanted: Boolean
        get() = synchronized(lock) {
            wantedFlag || (held?.let(::restartedSince) == true && triedUnder != rebootCounter()) || (failures > 0 && now() - failedAt >= waitBefore(failures - 1))
        }

    fun want() = synchronized(lock) {
        triggers++
        wantedFlag = true
    }

    private fun doubt() {
        held = held?.copy(confirmed = false)
        want()
    }

    /** Taken when a read begins; a trigger after it keeps a read [wanted] after this one ends. */
    fun begin(): Long = synchronized(lock) { triggers }

    fun finished(read: ScheduleRead, began: Long) = synchronized(lock) {
        when (read) {
            is ScheduleRead.Read    -> {
                held = HeldSchedule(read.schedule, confirmed = true)
                seen(read.schedule.clock)
                if (triggers == began) wantedFlag = false
                triedUnder = read.schedule.rebootCounter
                failures = 0
            }

            ScheduleRead.Abandoned  -> Unit
            else                    -> {
                held = held?.copy(confirmed = false)
                if (triggers == began) wantedFlag = false
                triedUnder = rebootCounter()
                failures++
                failedAt = now()
            }
        }
    }

    /**
     * Asked by a request for [profile] while the confirmed schedule differs from it: the user may have typed the rates
     * on the pump's menu, which writes no row that is known. True when a read is due, and then counted as done. A
     * profile asked for since the last read is due at once. The count starts again when a read gives other rates or
     * another program than the one before, and when another profile is asked for, as either says the user is at work
     * on the basal.
     */
    fun recheckDue(profile: List<Pair<Int, Double>>): Boolean = synchronized(lock) {
        val confirmed = current()?.takeIf { it.confirmed }?.schedule ?: return false
        val asked = (hourly(profile) as? Hourly.Rates)?.centi ?: return false
        val content = Triple(confirmed.program, confirmed.rates, asked)
        if (content != recheckOf) {
            recheckOf = content
            rechecks = 0
        }
        val since = maxOf(confirmed.readAt, recheckedAt)
        if (since >= askedAt && now() - since < waitBefore(rechecks)) return false
        rechecks++
        recheckedAt = now()
        true
    }

    /** No read could be tried, for want of a key: what is held is no longer confirmed, and a read stays wanted. */
    fun notTried() = synchronized(lock) { doubt() }

    /**
     * Rows of the pump's history seen for the first time, and the clock read with them. A row a later scan reads again
     * says nothing new. [rowsLost]: the pump wrote rows that were never read, a program change perhaps among them. A
     * clock change on the pump wants no read: [clock] is read after it, and the rates stay what they were.
     */
    fun scanned(newRows: List<HistoryRow>, clock: PumpClockReading, rowsLost: Boolean = false) = synchronized(lock) {
        seen(clock)
        when {
            rowsLost || newRows.any { it.type == PROGRAM_CHANGED } -> doubt()
        }
    }

    private fun seen(reading: PumpClockReading) {
        if (clock?.let { it.elapsedMillis > reading.elapsedMillis } != true) clock = reading
    }

    /**
     * A status read just now. A rate the confirmed schedule cannot explain at the pump's hour doubts the schedule and
     * wants a read. A read that gives back the same schedule is not repeated for the same rate and percent in the same
     * hour; another rate in that hour is new, and doubts again.
     */
    fun statusRead(status: SystemStatus) = synchronized(lock) {
        val confirmed = current()?.takeIf { it.confirmed }?.schedule ?: return
        val wall = pumpWallClock() ?: return
        if (status.mode != PumpMode.RUNNING) return
        if ((status.reservoir as? Reservoir.Level)?.let { it.centiUnits > 0 } != true) return
        if (hoursAround(wall).any { explains(confirmed.rates[it], status.tempBasalPercent, status.basalCentiUnitsPerHour) }) return
        val content = confirmed.program to confirmed.rates
        if (doubted != content) {
            doubted = content
            unexplained.clear()
        }
        if (unexplained.add(Triple(wall.hour, status.tempBasalPercent, status.basalCentiUnitsPerHour))) doubt()
    }

    /** The pump gives the scheduled rate scaled by the temporary percent, rounded to whole centi-units by a rule not recorded. */
    private fun explains(rate: Int, percent: Long, shown: Long): Boolean {
        val scaled = rate * percent
        return shown in scaled / 100..(scaled + 99) / 100
    }

    private fun hoursAround(wall: LocalDateTime): Set<Int> {
        val intoHour = Duration.ofMinutes(wall.minute.toLong()).plusSeconds(wall.second.toLong()).plusNanos(wall.nano.toLong()).toMillis()
        return buildSet {
            add(wall.hour)
            if (intoHour < HOUR_MARGIN_MILLIS) add((wall.hour + 23) % 24)
            if (HOUR_MILLIS - intoHour < HOUR_MARGIN_MILLIS) add((wall.hour + 1) % 24)
        }
    }

    /** The pump's wall clock now, from the newest clock reading; null before any. */
    fun pumpWallClock(): LocalDateTime? = synchronized(lock) { clock?.carriedTo(elapsed()) }

    /** The phone's clock at the pump wall-clock time [wall], from the newest reading; null before any. */
    fun phoneTimeOf(wall: LocalDateTime): Long? = synchronized(lock) {
        val reading = clock ?: return null
        val pumpNow = reading.carriedTo(elapsed())
        now() - Duration.between(pumpNow, wall).toMillis()
    }

    fun pumpHour(): Int? = pumpWallClock()?.hour

    /** The question for a percent temporary basal: the rate at [pumpHour] in centi-units per hour, or null unless confirmed. */
    fun confirmedRate(pumpHour: Int): Int? = synchronized(lock) { current()?.takeIf { it.confirmed }?.schedule?.rates?.getOrNull(pumpHour) }

    /** [profile] is the profile's rates in U/h of the pump's insulin, as seconds from midnight and rate. */
    fun check(profile: List<Pair<Int, Double>>): ProfileCheck = synchronized(lock) {
        val asked = when (val hourly = hourly(profile)) {
            is Hourly.Rates -> hourly.centi
            is Hourly.Unfit -> return ProfileCheck.Unfit(hourly.reason)
        }
        if (asked != lastAsked) {
            lastAsked = asked
            askedAt = now()
        }
        val now = current() ?: return ProfileCheck.NotRead
        if (!now.confirmed) return ProfileCheck.NotConfirmed
        val differs = (0 until YpsoScheduleReader.HOURS).filter { abs(now.schedule.rates[it] - asked[it]) > NEAREST_CENTI }
        if (differs.isNotEmpty()) return ProfileCheck.Differs(now.schedule.program, differs)
        ProfileCheck.Set
    }

    private sealed interface Hourly {

        class Rates(val centi: List<Double>) : Hourly

        class Unfit(val reason: UnfitProfile) : Hourly
    }

    /** The profile's rate for each of the pump's hours, in centi-units per hour, or why the pump cannot hold it. */
    private fun hourly(profile: List<Pair<Int, Double>>): Hourly {
        val values = profile.sortedBy { it.first }
        if (values.firstOrNull()?.first != 0) return Hourly.Unfit(UnfitProfile.NotFromMidnight)
        val offHour = values.zipWithNext().filter { (before, block) -> block.first % HOUR_SECONDS != 0 && abs(block.second - before.second) > REPRESENTATION_SLACK }
        if (offHour.isNotEmpty()) return Hourly.Unfit(UnfitProfile.OffTheHour(offHour.map { it.second.first }))
        val rates = values.map { it.second }.distinct()
        val outOfRange = rates.filter { it < -REPRESENTATION_SLACK || it * CENTI > YpsoLimits.HOURLY_RATE_MAX_CENTI_UNITS_PER_HOUR + NEAREST_CENTI }
        if (outOfRange.isNotEmpty()) return Hourly.Unfit(UnfitProfile.OutOfRange(outOfRange))
        return Hourly.Rates((0 until YpsoScheduleReader.HOURS).map { hour -> values.last { it.first <= hour * HOUR_SECONDS }.second * CENTI })
    }

    companion object {

        private const val PROGRAM_CHANGED = 6
        private const val HOUR_SECONDS = 3600
        private const val HOUR_MILLIS = HOUR_SECONDS * 1000L
        private const val CENTI = 100.0

        /** What a double adds to a rate typed in U/h: 0.35 is 35.00000000000001 centi-units. Far below the pump's step. */
        const val REPRESENTATION_SLACK = 1e-6

        /**
         * Half of the pump's step of one centi-unit per hour: a profile rate matches the pump rate nearest to it. A
         * percentage of a profile seldom lands on the step, and the user can only type the nearest rate on the pump.
         */
        const val NEAREST_CENTI = 0.5 + CENTI * REPRESENTATION_SLACK

        /**
         * Chosen: the intervals at which a failed read is retried, and a schedule that differs from the profile is read
         * again, each counted from the last read. The first three come at AAPS's 5-minute keepalive, while the user is
         * most likely at the pump's menu and AAPS sounds its alarm at every request; later ones at most hourly, so a
         * state left alone costs at most about one read an hour.
         */
        val READ_AGAIN_MINUTES = listOf(5L, 5L, 5L, 10L, 20L, 40L, 60L)

        /** Chosen: keepalive runs about every 5 minutes, and a read ends some seconds after the request that queued it. */
        const val READ_AGAIN_SLACK_MILLIS = 60_000L

        /** How long after the last read the [n]th read again, counted from 0, waits. */
        fun waitBefore(n: Int): Long = READ_AGAIN_MINUTES[minOf(n, READ_AGAIN_MINUTES.size - 1)] * 60_000L - READ_AGAIN_SLACK_MILLIS

        /**
         * Chosen: a status read this close to a full hour of the pump's clock may be of either hour. It covers the
         * clock reading's age and drift (tens of seconds were seen) and the time between the read and its phone time.
         */
        const val HOUR_MARGIN_MILLIS = 2 * 60_000L
    }
}

/** What the user is told about the pump's basal program, as a notification. */
interface YpsoBasalAlerts {

    /** The pump's [program] differs from the AAPS profile in [hours] of the pump's clock. */
    fun differs(program: BasalProgram, hours: List<Int>)

    fun matches()
}

/** Posts a mismatch once for each cause and takes it back once a confirmed schedule matches, or nothing is held. */
class MismatchBoard(private val alerts: YpsoBasalAlerts) {

    private var shown: ProfileCheck.Differs? = null

    @Synchronized fun review(check: ProfileCheck) {
        when (check) {
            is ProfileCheck.Differs                -> if (check != shown) {
                alerts.differs(check.program, check.hours)
                shown = check
            }

            ProfileCheck.Set, ProfileCheck.NotRead,
            is ProfileCheck.Unfit                  -> reset()

            ProfileCheck.NotConfirmed              -> Unit
        }
    }

    @Synchronized fun reset() {
        if (shown != null) alerts.matches()
        shown = null
    }
}
