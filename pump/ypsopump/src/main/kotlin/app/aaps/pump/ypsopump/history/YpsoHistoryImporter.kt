package app.aaps.pump.ypsopump.history

import app.aaps.core.data.model.TE
import app.aaps.core.data.pump.defs.PumpType
import app.aaps.core.data.ue.Action
import app.aaps.core.data.ue.Sources
import app.aaps.core.interfaces.db.PersistenceLayer
import app.aaps.core.interfaces.pump.PumpInsulin
import app.aaps.core.interfaces.pump.PumpRate
import app.aaps.core.interfaces.pump.PumpSuspendSync
import app.aaps.core.interfaces.pump.PumpSync
import app.aaps.pump.ypsopump.protocol.BolusStatus
import app.aaps.pump.ypsopump.protocol.HistoryAlarm
import app.aaps.pump.ypsopump.protocol.HistoryEvent
import app.aaps.pump.ypsopump.protocol.RunningBolusKind
import app.aaps.pump.ypsopump.protocol.SlowBolus
import app.aaps.pump.ypsopump.protocol.YpsoDecoding
import app.aaps.pump.ypsopump.protocol.YpsoHistory
import app.aaps.pump.ypsopump.tempbasal.TempBasalAttempt
import app.aaps.pump.ypsopump.tempbasal.TempBasalAttempts

/**
 * The id AAPS keeps a record of this pump under, from the ledger's generation and the row's event sequence. A dose
 * this driver gives takes the id of its own history row, so that the row and the dose are one record.
 */
fun ypsoPumpId(generation: Int, sequence: Long): Long {
    require(generation > 0 && sequence in 0..MAX_SEQUENCE) { "generation $generation, sequence $sequence" }
    return (generation.toLong() shl Int.SIZE_BITS) or sequence
}

private const val MAX_SEQUENCE = 0xFFFF_FFFFL

val RowKey.pumpId: Long get() = ypsoPumpId(generation, sequence)

/** The therapy event AAPS keeps for a row of the system history ring. */
internal data class SystemRecord(val type: TE.Type, val note: String?)

/** The therapy event AAPS keeps for [event] from the system ring, or null when the ring's event is not one AAPS records. */
internal fun systemRecord(event: HistoryEvent, primingNote: String): SystemRecord? = when (event) {
    is HistoryEvent.DateSet                -> SystemRecord(TE.Type.NOTE, "Pump date set to ${event.date}")
    is HistoryEvent.TimeSet                -> SystemRecord(TE.Type.NOTE, "Pump time set to ${event.time}")
    HistoryEvent.BatteryRemoved            -> SystemRecord(TE.Type.NOTE, "Pump battery removed")
    is HistoryEvent.CannulaPrimingFinished -> SystemRecord(TE.Type.NOTE, primingNote)
    is HistoryEvent.DeliveryStatusChanged  -> SystemRecord(if (event.active) TE.Type.PUMP_STARTED else TE.Type.PUMP_STOPPED, null)
    is HistoryEvent.Alarm                  -> SystemRecord(teType(event.alarm), alarmNote(event))
    else                                   -> null
}

/** The therapy event type AAPS knows for a pump alarm. */
internal fun teType(alarm: HistoryAlarm): TE.Type = when (alarm) {
    HistoryAlarm.BATTERY_REMOVED,
    HistoryAlarm.REUSABLE_ERROR,
    HistoryAlarm.BATTERY_REJECTED             -> TE.Type.NOTE
    HistoryAlarm.BATTERY_EMPTY,
    HistoryAlarm.LIPO_DISCHARGED              -> TE.Type.BATTERY_EMPTY
    HistoryAlarm.NO_CARTRIDGE,
    HistoryAlarm.CARTRIDGE_EMPTY              -> TE.Type.RESERVOIR_EMPTY
    HistoryAlarm.OCCLUSION                    -> TE.Type.OCCLUSION
    HistoryAlarm.AUTO_STOP                    -> TE.Type.PUMP_STOPPED
}

/** The note AAPS keeps with a pump alarm, naming the alarm and the parameters it carries. */
internal fun alarmNote(event: HistoryEvent.Alarm): String? {
    val text = when (event.alarm) {
        HistoryAlarm.BATTERY_REMOVED    -> "Pump battery removed"
        HistoryAlarm.BATTERY_EMPTY      -> "Pump battery empty"
        HistoryAlarm.REUSABLE_ERROR     -> "Pump error"
        HistoryAlarm.NO_CARTRIDGE       -> return null
        HistoryAlarm.CARTRIDGE_EMPTY    -> return null
        HistoryAlarm.OCCLUSION          -> "Occlusion"
        HistoryAlarm.AUTO_STOP          -> return null
        HistoryAlarm.LIPO_DISCHARGED    -> "Pump internal battery discharged"
        HistoryAlarm.BATTERY_REJECTED   -> "Pump battery rejected"
    }
    val parameters = when (event.alarm) {
        HistoryAlarm.BATTERY_EMPTY,
        HistoryAlarm.OCCLUSION,
        HistoryAlarm.LIPO_DISCHARGED,
        HistoryAlarm.BATTERY_REJECTED -> listOf(event.value1)
        HistoryAlarm.REUSABLE_ERROR   -> listOf(event.value1, event.value2, event.value3)
        else                          -> emptyList()
    }
    return if (parameters.any { it != 0 }) "$text (${parameters.joinToString(" ")})" else text
}

/**
 * What the import of one row came to, and the problem it shows, if any. [bound] is the bolus attempt the row bound,
 * which is done with once the row is marked handled.
 */
data class RowImport(val handling: RowHandling, val problem: HistoryProblem? = null, val bound: BoundAttempt? = null)

/** The bolus attempt of [temporaryId], bound to a row that shows the pump gave [givenCentiUnits], or null while it runs. */
data class BoundAttempt(val temporaryId: Long, val givenCentiUnits: Int?)

/**
 * Brings AAPS in line with one ledger row at a time, through [PumpSync]. A row the pump rewrote corrects the record it
 * made before, under the same id; the record keeps whatever AAPS did to it meanwhile, a removal included.
 */
class YpsoHistoryImporter(
    private val pumpSync: PumpSync,
    private val persistence: PersistenceLayer,
    private val ledger: YpsoHistoryLedger,
    private val primingNote: String
) {

    /**
     * AAPS takes a pump's records only from a minute before the first one it is given. It is given one before history
     * is read, so that no row a read brings is older than that: the end of a temporary basal at [now], which ends none.
     */
    suspend fun register(serial: String, now: Long) {
        if (!pumpSync.verifyPumpIdentification(PumpType.YPSOPUMP, serial)) pumpSync.syncStopTemporaryBasalWithPumpId(now, now, PumpType.YPSOPUMP, serial)
    }

    /**
     * Null when [row] waits for a later import: it is a square or combination bolus running, and [bolusStatus], the
     * pump's bolus status read [now] or null when not read, could not tell what it was programmed to.
     */
    suspend fun import(serial: String, row: LedgerRow, now: Long, bolusStatus: suspend () -> BolusStatus?): RowImport? {
        val type = row.row.type
        val time = row.time ?: return RowImport(RowHandling.IGNORED, HistoryProblem.ROW_WITHOUT_TIME.takeIf { type in INSULIN })
        val earlier = row.importedType
        if (earlier != null && family(earlier) != family(type))
            return RowImport(RowHandling.IGNORED, HistoryProblem.ROW_NOT_TAKEN.takeIf { type in INSULIN || earlier in INSULIN })
        val corrects = earlier != null
        val record = Record(serial, time, row.key.pumpId, corrects)
        return when (val event = (YpsoHistory.classify(row.row) as? YpsoDecoding.Ok)?.value) {
            is HistoryEvent.StandardBolusDone    -> record.bound(row.key, event.deliveredCentiUnits) ?: when {
                event.deliveredCentiUnits == 0 && !corrects -> ignored()
                else                                        -> taken(record.bolus(event.deliveredCentiUnits))
            }

            is HistoryEvent.ExtendedBolusDone    -> when {
                event.deliveredCentiUnits == 0 && !corrects -> ignored()
                event.elapsedMinutes == 0                   -> taken(record.endedInFirstMinute(event.deliveredCentiUnits))
                else                                        -> taken(record.extended(event.deliveredCentiUnits, event.elapsedMinutes))
            }

            is HistoryEvent.CombinationBolusDone -> {
                val later = event.deliveredCentiUnits - event.immediateCentiUnits
                when {
                    event.deliveredCentiUnits == 0 && !corrects -> ignored()
                    event.minutes == 0                          -> taken(record.endedInFirstMinute(event.deliveredCentiUnits))
                    else                                        -> taken(record.bolus(event.immediateCentiUnits) and (later == 0 && !corrects || record.extended(later, event.minutes)))
                }
            }

            is HistoryEvent.TempBasalStarted     -> record.tempBasal(event.percent, event.requestedMinutes, ended = false)
            is HistoryEvent.TempBasalEnded       -> record.tempBasal(event.percent, event.elapsedMinutes, ended = true)
            HistoryEvent.PumpStopped             -> record.stop(row.key)
            HistoryEvent.PumpRunning             -> imported { PumpSuspendSync.ended(pumpSync, time, record.id, PumpType.YPSOPUMP, serial) }
            HistoryEvent.RewindFinished          -> record.therapyEvent(TE.Type.INSULIN_CHANGE, null)
            HistoryEvent.PrimingFinished         -> record.therapyEvent(TE.Type.NOTE, primingNote)
            is HistoryEvent.CannulaPrimingFinished  -> record.therapyEvent(TE.Type.NOTE, primingNote)
            HistoryEvent.BatteryRemoved             -> record.therapyEvent(TE.Type.NOTE, "Pump battery removed")
            is HistoryEvent.DeliveryStatusChanged   -> record.therapyEvent(if (event.active) TE.Type.PUMP_STARTED else TE.Type.PUMP_STOPPED, null)
            is HistoryEvent.DailyTotalInsulin       -> ignored()
            is HistoryEvent.Alarm                -> record.therapyEvent(teType(event.alarm), alarmNote(event))
            is HistoryEvent.BolusRunning         ->
                if (event.kind == RunningBolusKind.STANDARD) record.bound(row.key, null) ?: ignored()
                else {
                    val slow = (bolusStatus() ?: return null).slow
                    when {
                        slow.state.active && slow.sequence == row.row.sequence -> taken(record.running(slow, event.kind == RunningBolusKind.COMBINATION))
                        // The row can be written before the bolus status shows its bolus.
                        now - time < SHOWN_WITHIN_MILLIS                                   -> return null
                        // Ended since the scan: the finished row, read next, makes the record.
                        else                                                               -> ignored()
                    }
                }
            else                                 -> RowImport(RowHandling.IGNORED, HistoryProblem.ROW_NOT_TAKEN.takeIf { type in BOLUS_TYPES })
        }
    }

    private inner class Record(val serial: String, val time: Long, val id: Long, val corrects: Boolean) {

        /**
         * A standard bolus row seen for the first time takes over the record of the driver's own bolus for it, if there
         * is one: at [deliveredCentiUnits] once finished, at the requested amount while running. The finished row then
         * corrects it by its pump id. Null when no attempt matches, or AAPS has no record under its temporary id or
         * takes none at the row's time: the attempt then keeps the row's sequence, so that no read sets it to 0 U and the
         * row's next revision binds it.
         */
        suspend fun bound(key: RowKey, deliveredCentiUnits: Int?): RowImport? {
            if (corrects) return null
            val attempt = ledger.bolusAttempts.bindable(key, time, deliveredCentiUnits ?: 0) ?: return null
            val amount = PumpInsulin((deliveredCentiUnits ?: attempt.centiUnits) / CENTI)
            if (pumpSync.syncBolusWithTempId(time, amount, attempt.temporaryId, null, id, PumpType.YPSOPUMP, serial))
                return RowImport(RowHandling.IMPORTED, bound = BoundAttempt(attempt.temporaryId, deliveredCentiUnits))
            ledger.bolusAttempts.seen(serial, attempt.temporaryId, key.sequence)
            return null
        }

        /** True when AAPS holds the bolus: created now, corrected, or created by an import cut short before. */
        suspend fun bolus(centiUnits: Int): Boolean {
            val created = pumpSync.syncBolusWithPumpId(time, PumpInsulin(centiUnits / CENTI), null, id, PumpType.YPSOPUMP, serial)
            return created || corrects || persistence.getBolusesFromTimeToTime(time, time, true).any { it.ids.isThis() }
        }

        /**
         * The slow block's total includes a combination's immediate part. Programmed amounts are the most the bolus can
         * give, and its finished row corrects both records under the same id.
         */
        suspend fun running(slow: SlowBolus, combination: Boolean): Boolean {
            val immediate = slow.immediateTotalCentiUnits.toInt()
            val later = extended(slow.totalCentiUnits.toInt() - immediate, slow.minutesProgrammed.toInt())
            return if (combination) bolus(immediate) and later else later
        }

        /**
         * What a slow bolus gives in its first minute it gives at once, so it is a bolus. The record its running row made
         * under the same id goes only once AAPS holds the bolus.
         */
        suspend fun endedInFirstMinute(centiUnits: Int): Boolean {
            val created = pumpSync.syncBolusWithPumpId(time, PumpInsulin(centiUnits / CENTI), null, id, PumpType.YPSOPUMP, serial)
            if (!created && persistence.getBolusesFromTimeToTime(time, time, true).none { it.ids.isThis() }) return false
            persistence.getExtendedBolusesStartingFromTimeToTime(time, time, true).filter { it.ids.isThis() }
                .forEach { persistence.invalidateExtendedBolus(it.id, Action.EXTENDED_BOLUS_REMOVED, Sources.Pump, listValues = emptyList()) }
            return true
        }

        suspend fun extended(centiUnits: Int, minutes: Int): Boolean {
            val duration = atLeastOneMinute(minutes)
            val created = pumpSync.syncExtendedBolusWithPumpId(time, PumpRate(centiUnits / CENTI), duration, false, id, PumpType.YPSOPUMP, serial)
            return created || corrects || persistence.getExtendedBolusesStartingFromTimeToTime(time, time + duration, true).any { it.ids.isThis() }
        }

        /**
         * A row seen for the first time takes over the record of the driver's own command for it, if there is one, so
         * that the two are one record; later revisions find that record by its pump id.
         */
        suspend fun tempBasal(percent: Int, minutes: Int, ended: Boolean): RowImport = imported {
            val rate = PumpRate(percent.toDouble())
            val attempt = if (corrects) null else ledger.tempBasalAttempts.bindable(serial, percent, time)
            val duration = if (ended) endedAfter(percent, minutes, attempt) else atLeastOneMinute(minutes)
            val bound = attempt != null &&
                pumpSync.syncTemporaryBasalWithTempId(time, rate, duration, false, attempt.temporaryId, null, id, PumpType.YPSOPUMP, serial)
            if (bound) ledger.tempBasalAttempts.done(serial, attempt.temporaryId)
            else pumpSync.syncTemporaryBasalWithPumpId(time, rate, duration, false, null, id, PumpType.YPSOPUMP, serial)
        }

        /**
         * An ended row's whole minutes put its end within a minute after them. An end AAPS already holds within that
         * minute, from the driver's own stop or a status read that showed none running, is the closer one and is kept.
         * Otherwise the end is the bound that makes AAPS count more insulin than the pump gave, not less: the minute's
         * end above 100 %, its start below, and no shorter than AAPS takes.
         */
        private suspend fun endedAfter(percent: Int, minutes: Int, attempt: TempBasalAttempt?): Long {
            val from = minutes * MINUTE_MILLIS
            val to = from + MINUTE_MILLIS + PUMP_STAMP_MILLIS
            val held = persistence.getTemporaryBasalsStartingFromTimeToTime(time - TempBasalAttempts.BIND_WINDOW_MILLIS, time + TempBasalAttempts.BIND_WINDOW_MILLIS, true)
                .firstOrNull { it.ids.pumpType == PumpType.YPSOPUMP && it.ids.pumpSerial == serial && (it.ids.pumpId == id || attempt != null && it.ids.temporaryId == attempt.temporaryId) }
                ?.let { it.timestamp + it.duration - time }
            return when {
                held != null && held > 0 && held in from..to -> held
                percent > NO_CHANGE                          -> to
                else                                         -> maxOf(from, SHORTEST_MILLIS)
            }
        }

        /**
         * A backlog brings newer rows in before older ones, so the Run that ends this Stop may have been imported before
         * it, finding nothing to end: a Run the ledger already holds gives the Stop its end at once.
         */
        suspend fun stop(key: RowKey): RowImport = imported {
            val run = ledger.nextOfType(key, STOP_OR_RUN)?.takeIf { it.time != null && YpsoHistory.classify(it.row) == YpsoDecoding.Ok(HistoryEvent.PumpRunning) }
            if (run == null) PumpSuspendSync.started(pumpSync, time, id, PumpType.YPSOPUMP, serial)
            else pumpSync.syncTemporaryBasalWithPumpId(
                time, PumpRate(0.0), (run.time!! - time).coerceAtLeast(1L), true, PumpSync.TemporaryBasalType.PUMP_SUSPEND, id, PumpType.YPSOPUMP, serial
            )
        }

        suspend fun therapyEvent(type: TE.Type, note: String?): RowImport = imported {
            pumpSync.insertTherapyEventIfNewWithTimestamp(time, type, note, id, PumpType.YPSOPUMP, serial)
        }

        private fun app.aaps.core.data.model.IDs.isThis(): Boolean = pumpId == id && pumpType == PumpType.YPSOPUMP && pumpSerial == serial
    }

    private inline fun imported(sync: () -> Unit): RowImport {
        sync()
        return RowImport(RowHandling.IMPORTED)
    }

    private fun ignored() = RowImport(RowHandling.IGNORED)

    private fun taken(taken: Boolean) = if (taken) RowImport(RowHandling.IMPORTED) else RowImport(RowHandling.IGNORED, HistoryProblem.ROW_NOT_TAKEN)

    internal companion object {

        private const val CENTI = 100.0
        private const val STOP_OR_RUN = 14
        private const val MINUTE_MILLIS = 60_000L

        private const val NO_CHANGE = 100

        /** Chosen: how long after its row's time a slow bolus may not yet show in the bolus status. */
        private const val SHOWN_WITHIN_MILLIS = 60_000L

        /** The shortest duration AAPS keeps a temporary basal with. */
        private const val SHORTEST_MILLIS = 1L

        /** A row is stamped with the pump's whole second, up to one before the moment it records. */
        private const val PUMP_STAMP_MILLIS = 1_000L

        /** Whole minutes elapsed: a delivery ended within its first minute reads 0, and AAPS keeps no record without a duration. */
        private fun atLeastOneMinute(minutes: Int): Long = maxOf(minutes, 1) * MINUTE_MILLIS

        /** Types 29–31 are the pump's bolus-aborted rows, whose values are not known. */
        val BOLUS_TYPES = setOf(1, 2, 3, 17, 18, 19, 29, 30, 31)
        val INSULIN = BOLUS_TYPES + setOf(9, 10, 14)

        /** A running row becomes its finished row in place; any other rewrite changes what the row means. */
        private fun family(type: Int): Int = when (type) {
            19, 2  -> 2
            1, 3   -> 3
            17, 18 -> 18
            9, 10  -> 10
            else   -> type
        }
    }
}
