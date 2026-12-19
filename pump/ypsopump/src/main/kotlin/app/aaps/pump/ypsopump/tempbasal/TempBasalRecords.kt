package app.aaps.pump.ypsopump.tempbasal

import app.aaps.core.data.pump.defs.PumpType
import app.aaps.core.interfaces.pump.PumpRate
import app.aaps.core.interfaces.pump.PumpSync
import app.aaps.pump.ypsopump.history.YpsoHistoryLedger
import app.aaps.pump.ypsopump.protocol.PumpMode
import app.aaps.pump.ypsopump.protocol.SystemStatus

/**
 * AAPS's records of this pump's temporary basals, as the driver's commands and status reads find them. A record follows
 * what the pump reported on the link, never what was asked; the history row later gives it its pump id and its exact
 * times.
 */
class TempBasalRecords(private val pumpSync: PumpSync, private val ledger: YpsoHistoryLedger) {

    private val attempts: TempBasalAttempts get() = ledger.tempBasalAttempts

    /** Recorded before the write goes out, under a temporary id that is the phone time it was sent at. */
    suspend fun sending(serial: String, percent: Int, minutes: Int, type: PumpSync.TemporaryBasalType, at: Long): Long {
        attempts.sending(serial, at, percent, minutes, at)
        pumpSync.addTemporaryBasalWithTempId(at, PumpRate(percent.toDouble()), minutes * MINUTE_MILLIS, false, at, type, PumpType.YPSOPUMP, serial)
        return at
    }

    /** The pump runs it, as a status read on the same link showed. */
    fun started(serial: String, temporaryId: Long) = attempts.confirmed(serial, temporaryId)

    /** The pump did not start it, or may not have: AAPS does not count it. A start the pump did make comes with its row. */
    suspend fun withdrawn(serial: String, temporaryId: Long) {
        pumpSync.invalidateTemporaryBasalWithTempId(temporaryId)
        attempts.done(serial, temporaryId)
    }

    /** What a process that died during a command left unsettled is withdrawn. */
    suspend fun withdrawUnsettled(serial: String) {
        attempts.unsettled(serial).forEach { withdrawn(serial, it.temporaryId) }
    }

    /**
     * A confirmed stop sent at [sentAt] and answered at [answeredAt] ended the temporary basal between the two: the one
     * AAPS has of this pump running then ends at the bound that makes AAPS count more insulin than the pump gave, the
     * answer above 100 % and the send below.
     */
    suspend fun stopped(serial: String, sentAt: Long, answeredAt: Long) {
        val running = running(serial) ?: return
        shorten(serial, running, if (running.rate > NO_CHANGE) answeredAt else sentAt)
    }

    /**
     * A status read at [readAt] showed no temporary basal: the one AAPS has of this pump running then ends at [readAt],
     * unless it began within [STATUS_LAG_MILLIS] before, when status may not show it yet.
     */
    suspend fun noneAt(serial: String, readAt: Long) {
        val running = running(serial)?.takeIf { it.timestamp < readAt - STATUS_LAG_MILLIS } ?: return
        shorten(serial, running, readAt)
    }

    /** The temporary basal AAPS has of this pump running now, a pump Stop aside: the history ends that. */
    private suspend fun running(serial: String): PumpSync.PumpState.TemporaryBasal? =
        pumpSync.expectedPumpState().temporaryBasal
            ?.takeIf { it.pumpType == PumpType.YPSOPUMP && it.pumpSerial == serial && it.type != PumpSync.TemporaryBasalType.PUMP_SUSPEND }

    private suspend fun shorten(serial: String, running: PumpSync.PumpState.TemporaryBasal, end: Long) {
        val rate = PumpRate(running.rate)
        val duration = (end - running.timestamp).coerceAtLeast(SHORTEST_MILLIS)
        val pumpId = running.pumpId
        if (pumpId != null) pumpSync.syncTemporaryBasalWithPumpId(running.timestamp, rate, duration, running.isAbsolute, null, pumpId, PumpType.YPSOPUMP, serial)
        else attempts.at(serial, running.timestamp)?.let {
            pumpSync.syncTemporaryBasalWithTempId(running.timestamp, rate, duration, running.isAbsolute, it.temporaryId, null, null, PumpType.YPSOPUMP, serial)
        }
    }

    /**
     * After an import that left no row waiting, the status read at [readAt], before that read of history, settles what
     * its rows could not:
     * - no temporary basal ran then: see [noneAt];
     * - one ran, the newest temporary basal row the history holds has not ended, and AAPS has none of this pump: AAPS
     *   ended it, as it does at a change of pump, and the rest is recorded from [readAt] under the read's phone time as
     *   its id. Remaining minutes may read one below: above 100 % the minute is added, so AAPS counts more insulin than
     *   the pump gives, not less. A newest row that has ended is of the one the status showed, ended since.
     */
    suspend fun settle(serial: String, status: SystemStatus, readAt: Long) {
        if (status.mode != PumpMode.RUNNING || !runs(status)) {
            noneAt(serial, readAt)
            return
        }
        val running = pumpSync.expectedPumpState().temporaryBasal
        if (running != null && running.pumpType == PumpType.YPSOPUMP && running.pumpSerial == serial) return
        if (ledger.newestOfTypes(serial, TEMP_BASAL_ROWS)?.row?.type == TEMP_BASAL_ENDED) return
        val percent = status.tempBasalPercent
        val remaining = (status.tempBasalMinutesRemaining + if (percent > NO_CHANGE) 1 else 0) * MINUTE_MILLIS
        if (remaining <= 0) return
        pumpSync.syncTemporaryBasalWithPumpId(readAt, PumpRate(percent.toDouble()), remaining, false, null, readAt, PumpType.YPSOPUMP, serial)
    }

    companion object {

        private const val MINUTE_MILLIS = 60_000L

        private const val NO_CHANGE = 100
        private const val TEMP_BASAL_ENDED = 10
        private val TEMP_BASAL_ROWS = listOf(9, TEMP_BASAL_ENDED)

        /** The shortest duration AAPS keeps a temporary basal with. */
        private const val SHORTEST_MILLIS = 1L

        /**
         * Chosen: a start shows in status within one second, the document says, and its row's whole-second stamp may
         * put the record's start up to a second before it.
         */
        const val STATUS_LAG_MILLIS = 2_000L

        /** The pump runs a temporary basal: its status shows another percent than 100, or minutes remaining. */
        fun runs(status: SystemStatus): Boolean = status.tempBasalPercent != 100L || status.tempBasalMinutesRemaining > 0
    }
}
