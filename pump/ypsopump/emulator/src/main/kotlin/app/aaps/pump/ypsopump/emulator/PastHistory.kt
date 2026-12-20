package app.aaps.pump.ypsopump.emulator

import app.aaps.pump.ypsopump.protocol.BasalProgram
import app.aaps.pump.ypsopump.protocol.HistoryRow
import app.aaps.pump.ypsopump.protocol.PumpMode
import java.time.Duration
import java.time.LocalDateTime
import kotlin.random.Random

/**
 * The event ring of a pump in use, as its own rules would have filled it over the past weeks of looping: temporary
 * basals, boluses, stops, cartridge changes, program switches, clock sets and a row at each midnight. Every delivery
 * ended before [until], and the pump is left running program A with nothing running.
 *
 * The pump's sequence counter is shared with its alarm and system rings, which leaves gaps in this one. Which events
 * take a number there is not known: here one does before each cartridge change, as for an alarm.
 */
internal object PastHistory {

    fun rows(until: LocalDateTime, lastSequence: Long, random: Random): ArrayList<HistoryEntry> {
        val drafts = Writer(until.minusDays(DAYS_GENERATED), random).apply { fill(until) }.drafts.takeLast(PumpLimits.EVENT_RING_SIZE)
        check(drafts.size == PumpLimits.EVENT_RING_SIZE)
        var sequence = lastSequence
        val rows = drafts.asReversed().mapTo(ArrayList()) { row ->
            HistoryEntry(row.stamp, row.type, row.value1, row.value2, row.value3, sequence).also { sequence -= 1 + row.numbersBefore }
        }
        rows.reverse()
        return rows
    }

    /**
     * The alarm and system history rings of a pump in use, both full and older than the event ring's oldest row, with
     * sequences below its oldest. Their layout is the event row's (both are read as 19-byte rows).
     * The alarm types cycle through those seen in the event ring; the system rows carry type 0 and zero values because
     * neither the pump's system row types nor their values are known yet. Each row carries its own timestamp and
     * sequence, so a test can tell rows and rings apart and their order by sequence holds as in the event ring.
     */
    fun rings(events: ArrayList<HistoryEntry>): Pair<ArrayList<HistoryEntry>, ArrayList<HistoryEntry>> {
        val oldest = events.first()
        val alarmBase = oldest.pumpSeconds - 1 - PumpLimits.ALARM_RING_SIZE * ALARM_SPACING_SECONDS
        val systemBase = alarmBase - PumpLimits.SYSTEM_RING_SIZE * SYSTEM_SPACING_SECONDS
        val alarmSequenceBase = oldest.sequence - 1 - PumpLimits.ALARM_RING_SIZE
        val systemSequenceBase = alarmSequenceBase - PumpLimits.SYSTEM_RING_SIZE
        val alarms = ArrayList<HistoryEntry>(PumpLimits.ALARM_RING_SIZE)
        for (age in 0 until PumpLimits.ALARM_RING_SIZE) {
            alarms += HistoryEntry(
                alarmBase + age * ALARM_SPACING_SECONDS, ALARM_TYPES[age % ALARM_TYPES.size], 0, 0, 0,
                alarmSequenceBase + age
            )
        }
        val system = ArrayList<HistoryEntry>(PumpLimits.SYSTEM_RING_SIZE)
        for (age in 0 until PumpLimits.SYSTEM_RING_SIZE) {
            system += HistoryEntry(systemBase + age * SYSTEM_SPACING_SECONDS, 0, 0, 0, 0, systemSequenceBase + age)
        }
        return alarms to system
    }

    /** The alarm types the event ring has shown: battery empty, no cartridge, cartridge empty. */
    private val ALARM_TYPES = intArrayOf(101, 103, 104)
    private const val ALARM_SPACING_SECONDS = 6 * 3600L
    private const val SYSTEM_SPACING_SECONDS = 12 * 3600L

    private class Draft(val stamp: Long, val type: Int, var value1: Int, var value2: Int, val value3: Int, val numbersBefore: Int)

    private class Writer(private var clock: LocalDateTime, private val random: Random) {

        val drafts = ArrayList<Draft>()
        private var program = BasalProgram.A
        private var slowEndsAt: LocalDateTime = clock

        fun fill(until: LocalDateTime) {
            val last = until.minus(QUIET_BEFORE_CREATION)
            while (clock < last) {
                when (random.nextInt(1000)) {
                    in 0 until 5    -> if (noExtendedBolus()) cartridgeChange() else tempBasal()
                    in 5 until 20   -> if (noExtendedBolus()) shortStop() else tempBasal()
                    in 20 until 22  -> switchProgram()
                    in 22 until 24  -> setTime()
                    in 24 until 29  -> if (noExtendedBolus()) extendedBolus() else tempBasal()
                    in 29 until 80  -> pass(random.nextLong(20 * 60L, 60 * 60L))
                    else            -> tempBasal()
                }
            }
            if (program != BasalProgram.A) switchProgram()
            pass(Duration.between(clock, until).seconds - 1)
        }

        private fun noExtendedBolus() = clock >= slowEndsAt

        private fun write(type: Int, value1: Int = 0, value2: Int = 0, value3: Int = 0, at: LocalDateTime = clock, numbersBefore: Int = 0): Draft =
            Draft(Duration.between(HistoryRow.PUMP_EPOCH, at).seconds, type, value1, value2, value3, numbersBefore).also { drafts += it }

        private fun pass(seconds: Long) {
            val next = clock.plusSeconds(seconds)
            var midnight = clock.toLocalDate().plusDays(1).atStartOfDay()
            while (midnight <= next) {
                write(PumpRules.DAILY_TOTAL, at = midnight)
                midnight = midnight.plusDays(1)
            }
            clock = next
        }

        private fun tempBasal() {
            val percent = TEMP_BASAL_PERCENTS.random(random)
            val minutes = TEMP_BASAL_MINUTES.random(random)
            val ran = if (random.nextInt(4) == 0) minutes * 60L else random.nextLong(30, minutes * 60L)
            val row = write(PumpRules.TEMP_BASAL_ENDED, percent)
            if (random.nextInt(100) < 10 && noExtendedBolus()) {
                val bolusAt = random.nextLong(5, ran - BOLUS_SECONDS_MAX)
                pass(bolusAt)
                standardBolus()
                pass(ran - bolusAt)
            } else pass(ran)
            row.value2 = (ran / 60).toInt()
            pass(random.nextLong(2, 120))
        }

        private fun standardBolus() {
            val total = random.nextInt(1, 151) * PumpLimits.BOLUS_STEP_CENTI_UNITS
            val given = if (random.nextInt(20) == 0) random.nextInt(0, total) else total
            write(PumpRules.STANDARD_DONE, given)
        }

        private fun extendedBolus() {
            val minutes = random.nextInt(1, 9) * PumpLimits.EXTENDED_BOLUS_MINUTE_STEP
            val total = random.nextInt(5, 51) * PumpLimits.BOLUS_STEP_CENTI_UNITS
            if (random.nextBoolean()) write(PumpRules.SQUARE_DONE, total, minutes)
            else write(PumpRules.COMBINATION_DONE, total, random.nextInt(1, total / PumpLimits.BOLUS_STEP_CENTI_UNITS) * PumpLimits.BOLUS_STEP_CENTI_UNITS, minutes)
            slowEndsAt = clock.plusMinutes(minutes.toLong())
            pass(random.nextLong(5, 60))
        }

        private fun shortStop() {
            write(PumpRules.STOP_OR_RUN, PumpMode.STOPPED.wire)
            pass(random.nextLong(60, 45 * 60L))
            write(PumpRules.STOP_OR_RUN, PumpMode.RUNNING.wire)
            pass(random.nextLong(2, 120))
        }

        private fun cartridgeChange() {
            write(PumpRules.STOP_OR_RUN, PumpMode.STOPPED.wire, numbersBefore = 1)
            pass(random.nextLong(60, 600))
            write(PumpRules.REWIND_FINISHED)
            pass(random.nextLong(60, 300))
            write(PumpRules.PRIMING_FINISHED)
            pass(random.nextLong(30, 180))
            write(PumpRules.STOP_OR_RUN, PumpMode.RUNNING.wire)
            pass(random.nextLong(2, 120))
        }

        private fun switchProgram() {
            program = if (program == BasalProgram.A) BasalProgram.B else BasalProgram.A
            write(PumpRules.PROGRAM_CHANGED, program.wire.toInt())
            pass(random.nextLong(2, 120))
        }

        /** The user sets the drifted clock by hand: the row is stamped with the clock it replaced. */
        private fun setTime() {
            if (clock.hour !in 9..20) return pass(60)
            val set = clock.plusSeconds(random.nextLong(-90, 91).takeIf { it != 0L } ?: 1L)
            write(PumpRules.TIME_SET, set.hour, set.minute, set.second)
            clock = set
            pass(random.nextLong(2, 120))
        }
    }

    private const val DAYS_GENERATED = 100L
    private const val BOLUS_SECONDS_MAX = 20L
    private val QUIET_BEFORE_CREATION: Duration = Duration.ofHours(4)
    private val TEMP_BASAL_PERCENTS = (0..25).map { it * 10 } - 100
    private val TEMP_BASAL_MINUTES = listOf(30, 60, 120)
}
