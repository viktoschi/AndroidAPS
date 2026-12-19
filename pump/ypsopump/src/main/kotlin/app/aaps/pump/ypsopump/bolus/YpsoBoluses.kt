package app.aaps.pump.ypsopump.bolus

import app.aaps.core.data.model.BS
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.pump.PumpInsulin
import app.aaps.pump.ypsopump.driver.CommandStart
import app.aaps.pump.ypsopump.driver.YpsoPumpDriver
import app.aaps.pump.ypsopump.history.BolusEnd
import app.aaps.pump.ypsopump.history.HistoryOutcome
import app.aaps.pump.ypsopump.history.RowKey
import app.aaps.pump.ypsopump.history.YpsoHistoryLedger
import app.aaps.pump.ypsopump.link.EncryptedWrite
import app.aaps.pump.ypsopump.link.StatusRead
import app.aaps.pump.ypsopump.protocol.BolusBlock
import app.aaps.pump.ypsopump.protocol.BolusState
import app.aaps.pump.ypsopump.protocol.FastBolus
import app.aaps.pump.ypsopump.protocol.PumpMode
import app.aaps.pump.ypsopump.protocol.Reservoir
import app.aaps.pump.ypsopump.protocol.SystemStatus
import app.aaps.pump.ypsopump.protocol.YpsoAmounts
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic
import app.aaps.pump.ypsopump.protocol.YpsoCommands
import app.aaps.pump.ypsopump.protocol.YpsoEncoding
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import java.util.concurrent.atomic.AtomicReference

/** Why a standard bolus was not sent, read from the pump's status before anything went to it. Nothing was stored. */
sealed interface BolusRefusal {

    /** [units] does not round to an amount the pump takes. */
    data class OutOfRange(val units: Double) : BolusRefusal

    /** No pump, no usable key, or the driver is stopped. */
    data object NoPump : BolusRefusal

    /** The pump restarted and its history has not been read since. */
    data object RestartNotAcknowledged : BolusRefusal

    data object PumpStopped : BolusRefusal

    /** The pump does not know its insulin level, or has none: it delivers nothing. */
    data object NoInsulin : BolusRefusal

    /** The pump holds [levelCentiUnits], less than asked for. */
    data class AboveLevel(val levelCentiUnits: Long) : BolusRefusal

    /** A standard bolus is delivering: a second could not be told apart from it. */
    data object BolusRunning : BolusRefusal
}

/** How a standard bolus command ended. Amounts are in centi-units of pump insulin. */
sealed interface BolusOutcome {

    /** Its history row shows the pump gave all of it. */
    data class Given(val centiUnits: Int) : BolusOutcome

    /** Its history row shows the pump gave [givenCentiUnits] of [requestedCentiUnits]. */
    data class Partly(val givenCentiUnits: Int, val requestedCentiUnits: Int) : BolusOutcome

    /** The pump gave none of it: it refused the write, the write never left, or a whole read found no row for it. */
    data class NotGiven(val reason: String) : BolusOutcome

    /** The user stopped it, and its history row shows the pump gave [givenCentiUnits] of [requestedCentiUnits]. */
    data class Stopped(val givenCentiUnits: Int, val requestedCentiUnits: Int) : BolusOutcome

    /** The user stopped it before it was written: nothing was sent and nothing stored. */
    data object StoppedBeforeSent : BolusOutcome

    /** The pump may have given any part of it. AAPS counts [requestedCentiUnits] until the pump's history says. */
    data class Unknown(val reason: String, val requestedCentiUnits: Int) : BolusOutcome

    data class Refused(val refusal: BolusRefusal) : BolusOutcome

    /** Status or history could not be read before anything was sent. */
    data class NotRead(val reason: String) : BolusOutcome

    /** AAPS took no record of it, so it was not sent. */
    data object NotRecorded : BolusOutcome

    /** The driver was stopped, the pump forgotten or the key changed before anything was sent. */
    data object Abandoned : BolusOutcome

    val success: Boolean get() = this is Given || this is Stopped
}

/**
 * The standard bolus command, run by the command queue on a link it opened. It reads status and refuses what the pump
 * cannot carry out, records the bolus, sends it once, follows it in the pump's bolus status, then reads history, whose
 * row gives the record the amount the pump gave. A write is never sent again by the driver.
 *
 * A stop the user asks for is sent once as the cancel of the fast block, as soon as the command sees it once the pump
 * accepted the bolus: the cancel names no bolus, and the pump refuses a second standard bolus while one delivers.
 */
class YpsoBoluses(
    private val driver: YpsoPumpDriver,
    private val records: BolusRecords,
    private val ledger: YpsoHistoryLedger,
    private val readHistory: suspend (serial: String, fastIdle: Boolean?) -> HistoryOutcome,
    private val queueHistoryRead: () -> Unit,
    private val progress: (PumpInsulin) -> Unit,
    private val stopPressed: () -> Boolean,
    private val serial: () -> String?,
    private val aapsLogger: AAPSLogger,
    private val now: () -> Long,
    private val elapsed: () -> Long,
    private val pause: suspend (Long) -> Unit
) {

    private class Run {

        val stopAsked = CompletableDeferred<Unit>()
        val stopped: Boolean get() = stopAsked.isCompleted
        var cancel: EncryptedWrite? = null
    }

    private val running = AtomicReference<Run?>()

    /** Asks the running bolus command to stop its bolus, from any thread. Without one, nothing happens. */
    fun stop() {
        running.get()?.stopAsked?.complete(Unit)
    }

    /** [units] of pump insulin, rounded to the pump's step as the protocol rounds it. */
    suspend fun deliver(units: Double, type: BS.Type): BolusOutcome {
        val run = Run()
        running.set(run)
        try {
            return deliver(units, type, run)
        } finally {
            running.compareAndSet(run, null)
        }
    }

    private suspend fun deliver(units: Double, type: BS.Type, run: Run): BolusOutcome {
        val centiUnits = (YpsoAmounts.bolusCentiUnits(units) as? YpsoEncoding.Ok)?.value
        val body = centiUnits?.let { (YpsoCommands.standardBolus(it) as? YpsoEncoding.Ok)?.value }
        if (centiUnits == null || body == null) return BolusOutcome.Refused(BolusRefusal.OutOfRange(units))
        val pump = serial() ?: return BolusOutcome.Refused(BolusRefusal.NoPump)
        val start = driver.beginCommand() ?: return BolusOutcome.Refused(BolusRefusal.NoPump)
        val status = when (val read = driver.readStatus()) {
            is StatusRead.Read -> read.status
            else               -> return BolusOutcome.NotRead(read.toString())
        }
        val fast = driver.readBolusStatus()?.fast ?: return BolusOutcome.NotRead("bolus status not read")
        if (!driver.isCurrent(start)) return BolusOutcome.Abandoned
        refusal(status, fast, centiUnits)?.let {
            queueHistoryRead()
            return BolusOutcome.Refused(it)
        }
        // The 0 U settle and the row's binding need a row below the bolus's: a pump paired, or its ring renewed, since
        // history was last read has none yet. An earlier bolus still waiting is settled first, so that this one is not
        // taken for it.
        val read = if (ledger.newest(pump) == null || ledger.bolusAttempts.all(pump).isNotEmpty()) readHistory(pump, null) else null
        if (!driver.isCurrent(start)) return BolusOutcome.Abandoned
        val baseline = ledger.newest(pump) ?: return BolusOutcome.NotRead("history: $read")
        val outcome = send(pump, start, body, centiUnits, type, baseline, run)
        aapsLogger.info(LTag.PUMP, "YpsoPump bolus of $centiUnits cU: $outcome")
        return outcome
    }

    private fun refusal(status: SystemStatus, fast: FastBolus, centiUnits: Int): BolusRefusal? {
        val level = (status.reservoir as? Reservoir.Level)?.centiUnits
        return when {
            driver.restartSeen               -> BolusRefusal.RestartNotAcknowledged
            status.mode != PumpMode.RUNNING  -> BolusRefusal.PumpStopped
            level == null || level <= 0      -> BolusRefusal.NoInsulin
            fast.state != BolusState.IDLE    -> BolusRefusal.BolusRunning
            level < centiUnits               -> BolusRefusal.AboveLevel(level)
            else                             -> null
        }
    }

    private suspend fun send(pump: String, start: CommandStart, body: ByteArray, centiUnits: Int, type: BS.Type, baseline: RowKey, run: Run): BolusOutcome {
        // The queue marks the stop before it calls stop(), which can come before this command registered its run.
        if (run.stopped || stopPressed()) return BolusOutcome.StoppedBeforeSent
        val id = records.sending(pump, centiUnits, type, now(), baseline) ?: return BolusOutcome.NotRecorded
        val writtenAt: Long
        val written = try {
            driver.writeCommand(start, YpsoCharacteristic.BOLUS_START_STOP, body)
        } finally {
            writtenAt = elapsed()
            records.written(pump, id, now())
        }
        when (written) {
            EncryptedWrite.Accepted                               -> Unit
            is EncryptedWrite.Unknown, EncryptedWrite.KeyRejected -> return BolusOutcome.Unknown(written.toString(), centiUnits)
            else                                                  -> {
                records.notGiven(pump, id)
                return BolusOutcome.NotGiven(if (written is EncryptedWrite.Refused) "refused with ${written.status.code}" else "not sent: $written")
            }
        }
        val followed = when (val followed = follow(pump, start, id, centiUnits, baseline, writtenAt, run)) {
            is Followed.Ended -> followed
            is Followed.Lost  -> return BolusOutcome.Unknown(followed.reason, centiUnits)
        }
        val history = readHistory(pump, followed.fastIdle)
        if (!driver.isCurrent(start)) return BolusOutcome.Unknown("the driver changed during the bolus", centiUnits)
        val given = when (val end = (history as? HistoryOutcome.Read)?.boluses?.get(id)) {
            is BolusEnd.Bound -> end.centiUnits ?: return BolusOutcome.Unknown("its history row still runs", centiUnits)
            BolusEnd.NotGiven -> return BolusOutcome.NotGiven("its history has no row for it")
            null              -> return BolusOutcome.Unknown("history: $history", centiUnits)
        }
        progress(PumpInsulin(given / CENTI))
        return when {
            given == centiUnits -> BolusOutcome.Given(given)
            run.stopped         -> BolusOutcome.Stopped(given, centiUnits)
            else                -> BolusOutcome.Partly(given, centiUnits)
        }
    }

    private sealed interface Followed {

        class Ended(val fastIdle: Boolean) : Followed

        class Lost(val reason: String) : Followed
    }

    /**
     * Reads bolus status until the fast block no longer delivers this bolus, or no longer than a bolus at half the
     * pump's speed would run. A block that delivers above [baseline] the amount asked for is this bolus: its sequence
     * is its row's, which binds the row to it alone. The first read follows the write at once, so that even a short
     * bolus is seen; an idle block ends the following only when its read began once a start would show. Times are
     * [elapsed]. Lost when a read failed, the driver changed, or the stop's answer was lost, which closes the link.
     */
    private suspend fun follow(pump: String, start: CommandStart, id: Long, centiUnits: Int, baseline: RowKey, writtenAt: Long, run: Run): Followed {
        val until = elapsed() + 2 * centiUnits * MILLIS_PER_CENTI_UNIT + END_MARGIN_MILLIS
        val shows = writtenAt + BolusRecords.START_SHOWS_MILLIS
        var seen: Long? = null
        var wait: Long? = null
        while (true) {
            wait?.let { rest(run, it.coerceIn(MIN_POLL_MILLIS, POLL_MILLIS)) }
            if (run.stopped && run.cancel == null) {
                val cancel = driver.writeCommand(start, YpsoCharacteristic.BOLUS_START_STOP, YpsoCommands.cancelBolus(BolusBlock.FAST))
                run.cancel = cancel
                if (cancel is EncryptedWrite.Unknown || cancel == EncryptedWrite.KeyRejected) return Followed.Lost("stop: $cancel")
                if (cancel == EncryptedWrite.Accepted) {
                    wait = MIN_POLL_MILLIS
                    continue
                }
            }
            val readAt = elapsed()
            val fast = driver.readBolusStatus()?.fast
            if (fast == null || !driver.isCurrent(start)) return Followed.Lost("bolus status not read")
            val delivering = fast.state != BolusState.IDLE
            val ours = delivering && (seen?.let { fast.sequence == it } ?: (fast.sequence > baseline.sequence && fast.totalCentiUnits == centiUnits.toLong()))
            if (!ours && seen == null && !delivering && readAt < shows) {
                wait = shows - elapsed()
                continue
            }
            if (!ours) return Followed.Ended(fastIdle = !delivering)
            if (seen == null) {
                seen = fast.sequence
                records.seen(pump, id, fast.sequence)
            }
            progress(PumpInsulin(fast.injectedCentiUnits / CENTI))
            wait = (fast.totalCentiUnits - fast.injectedCentiUnits) * MILLIS_PER_CENTI_UNIT
            if (elapsed() >= until) return Followed.Ended(fastIdle = false)
        }
    }

    /** A stop asked for ends the pause until the cancel is sent. */
    private suspend fun rest(run: Run, millis: Long) = when {
        run.cancel != null -> pause(millis)
        else               -> coroutineScope {
            val pausing = async { pause(millis) }
            select {
                pausing.onAwait { }
                run.stopAsked.onAwait { }
            }
            pausing.cancel()
        }
    }

    companion object {

        private const val CENTI = 100.0

        /** A standard bolus at the manual's 0.555 U/s; a pump gave 0.45 to 0.56 U/s, the protocol document says. */
        const val MILLIS_PER_CENTI_UNIT = 18L

        /** Chosen: the progress moves about once a second. */
        const val POLL_MILLIS = 1_000L

        /** Chosen: the shortest pause between two reads while a bolus delivers. */
        const val MIN_POLL_MILLIS = 250L

        /** Chosen: added to twice the bolus's time before the command stops following it and reads history. */
        const val END_MARGIN_MILLIS = 10_000L
    }
}
