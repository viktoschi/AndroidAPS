package app.aaps.pump.ypsopump.bolus

import app.aaps.core.data.model.EB
import app.aaps.core.data.pump.defs.PumpType
import app.aaps.core.data.ue.Action
import app.aaps.core.data.ue.Sources
import app.aaps.core.interfaces.db.PersistenceLayer
import app.aaps.core.interfaces.pump.PumpRate
import app.aaps.core.interfaces.pump.PumpSync
import app.aaps.pump.ypsopump.history.CompleteRead
import app.aaps.pump.ypsopump.history.YpsoHistoryLedger

/**
 * The record AAPS holds for an extended bolus start: written before the write goes out, under a negative pump id, the
 * phone time it was sent at negated, which no history row's id can be. It counts the request until the pump's history
 * shows the bolus under its row's own record, or shows that nothing came of the start.
 */
class ExtendedRecords(private val pumpSync: PumpSync, private val persistence: PersistenceLayer, private val ledger: YpsoHistoryLedger, private val now: () -> Long) {

    /** Written at [sentAt], before the write: false when AAPS took no record, and then nothing may be sent. */
    suspend fun write(serial: String, centiUnits: Int, minutes: Int, sentAt: Long): Boolean =
        pumpSync.syncExtendedBolusWithPumpId(sentAt, PumpRate(centiUnits / CENTI), minutes * 60_000L, false, -sentAt, PumpType.YPSOPUMP, serial)

    /** The write of the start sent at [sentAt] did nothing. */
    suspend fun remove(serial: String, sentAt: Long) {
        held(serial).firstOrNull { it.ids.pumpId == -sentAt }?.let { remove(it) }
    }

    private suspend fun remove(record: EB) {
        persistence.invalidateExtendedBolus(record.id, Action.EXTENDED_BOLUS_REMOVED, Sources.Pump, listValues = emptyList())
    }

    /** The valid start records of the pump of [serial] from the last [HELD_MILLIS]; one cut by a row's record included. */
    suspend fun held(serial: String): List<EB> =
        persistence.getExtendedBolusesStartingFromTime(now() - HELD_MILLIS, true)
            .filter { it.ids.pumpType == PumpType.YPSOPUMP && it.ids.pumpSerial == serial && (it.ids.pumpId ?: 0L) < 0L }

    /**
     * Removes each start record [read] settles. Its baseline is the newest row the ledger saw before the record was
     * written: the start's own row, if the pump wrote one, is newer. [startedAt] is when the plugin started, or null.
     */
    suspend fun settle(serial: String, read: CompleteRead, startedAt: Long?) {
        for (record in held(serial)) {
            val baseline = ledger.newestSeenBefore(serial, record.timestamp)
            val settled = read.reachedCursor &&
                baseline != null &&
                !ledger.unsettledSlowAbove(baseline) &&
                startedAt != null && read.began >= startedAt + BolusRecords.START_SHOWS_MILLIS &&
                (ledger.slowAbove(baseline) || read.slowIdle)
            if (settled) remove(record)
        }
    }

    companion object {

        private const val CENTI = 100.0

        /** Chosen: a day, twice the longest extended bolus; a start record still held then has counted its request in full. */
        const val HELD_MILLIS = 24 * 3_600_000L
    }
}
