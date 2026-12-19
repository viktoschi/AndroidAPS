package app.aaps.pump.ypsopump.bolus

import app.aaps.core.data.model.BS
import app.aaps.core.data.pump.defs.PumpType
import app.aaps.core.interfaces.pump.PumpInsulin
import app.aaps.core.interfaces.pump.PumpSync
import app.aaps.pump.ypsopump.history.CompleteRead
import app.aaps.pump.ypsopump.history.RowKey
import app.aaps.pump.ypsopump.history.YpsoHistoryLedger

/**
 * AAPS's records of the standard boluses this driver sends. A record counts the requested amount from before the write
 * until the bolus's history row binds it, which gives it the row's amount and pump id, or until a read proves the pump
 * gave none.
 */
class BolusRecords(private val pumpSync: PumpSync, private val ledger: YpsoHistoryLedger) {

    private val attempts: BolusAttempts get() = ledger.bolusAttempts

    /**
     * Recorded before the write goes out, under a temporary id that is the phone time it was sent at. [baseline] is the
     * newest row the ledger holds: the bolus's row can only be newer. Null when an attempt already waits under that id,
     * or AAPS took no record, whatever the reason: then nothing may be sent, and no attempt is kept for it.
     */
    suspend fun sending(serial: String, centiUnits: Int, type: BS.Type, at: Long, baseline: RowKey): Long? {
        if (!attempts.sending(serial, at, centiUnits, baseline)) return null
        if (pumpSync.addBolusWithTempId(at, PumpInsulin(centiUnits / CENTI), at, type, PumpType.YPSOPUMP, serial)) return at
        attempts.done(serial, at)
        return null
    }

    /** The write left the phone, whatever its answer; [at] is taken after it returned. */
    fun written(serial: String, temporaryId: Long, at: Long) = attempts.written(serial, temporaryId, at)

    /** The driver starts at [at]: a write an attempt left unmarked, if it went out, went out before. */
    fun started(serial: String, at: Long) = attempts.unwrittenWritten(serial, at)

    /** A bolus status read on the same link showed it delivering under [sequence], its row's. */
    fun seen(serial: String, temporaryId: Long, sequence: Long) = attempts.seen(serial, temporaryId, sequence)

    /** The pump gave none of it: the record keeps its time and counts 0 U. */
    suspend fun notGiven(serial: String, temporaryId: Long) {
        pumpSync.syncBolusWithTempId(temporaryId, PumpInsulin(0.0), temporaryId, null, null, PumpType.YPSOPUMP, serial)
        attempts.done(serial, temporaryId)
    }

    /**
     * Sets to 0 U each attempt [read] proves the pump gave nothing for. Its bolus status, read [START_SHOWS_MILLIS] or
     * more after the write, showed no standard bolus delivering, so any the write started had ended and its row was
     * final; its scan brought in every row above the attempt's baseline, in the same generation; and none of those rows
     * bound the attempt or was a bolus row AAPS could not take. One a status read saw delivering is never set to 0 U.
     * Returns the temporary ids of those set to 0 U.
     */
    suspend fun settle(serial: String, read: CompleteRead): List<Long> {
        if (!read.fastIdle || !read.reachedCursor) return emptyList()
        val generation = ledger.newest(serial)?.generation ?: return emptyList()
        val settled = mutableListOf<Long>()
        for (attempt in attempts.all(serial)) {
            val written = attempt.writtenAt ?: continue
            if (attempt.sequence == null && attempt.baseline.generation == generation && read.began >= written + START_SHOWS_MILLIS && !ledger.uncountedBolusAbove(attempt.baseline)) {
                notGiven(serial, attempt.temporaryId)
                settled += attempt.temporaryId
            }
        }
        return settled
    }

    companion object {

        private const val CENTI = 100.0

        /**
         * Chosen: the first bolus status read after the write's answer showed the start in every run, the protocol
         * document says, but none was taken sooner than about 0.55 s after the answer. The margin covers the answer's
         * transit.
         */
        const val START_SHOWS_MILLIS = 1_500L
    }
}
