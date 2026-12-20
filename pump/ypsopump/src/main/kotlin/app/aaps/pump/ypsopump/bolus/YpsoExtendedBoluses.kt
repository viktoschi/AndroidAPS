package app.aaps.pump.ypsopump.bolus

import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.pump.ypsopump.driver.YpsoPumpDriver
import app.aaps.pump.ypsopump.history.HistoryOutcome
import app.aaps.pump.ypsopump.history.YpsoHistoryLedger
import app.aaps.pump.ypsopump.link.EncryptedWrite
import app.aaps.pump.ypsopump.link.StatusRead
import app.aaps.pump.ypsopump.protocol.BolusBlock
import app.aaps.pump.ypsopump.protocol.BolusState
import app.aaps.pump.ypsopump.protocol.PumpMode
import app.aaps.pump.ypsopump.protocol.Reservoir
import app.aaps.pump.ypsopump.protocol.SlowBolus
import app.aaps.pump.ypsopump.protocol.SystemStatus
import app.aaps.pump.ypsopump.protocol.YpsoAmounts
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic
import app.aaps.pump.ypsopump.protocol.YpsoCommands
import app.aaps.pump.ypsopump.protocol.YpsoEncoding
import kotlinx.coroutines.CancellationException

/** Why an extended bolus was not sent, found before anything went to the pump. Nothing was stored. */
sealed interface ExtendedRefusal {

    /** [units] over [minutes] is not an extended bolus the pump takes. */
    data class OutOfRange(val units: Double, val minutes: Int) : ExtendedRefusal

    /** No pump, no usable key, or the driver is stopped. */
    data object NoPump : ExtendedRefusal

    /** The pump restarted and its history has not been read since. */
    data object RestartNotAcknowledged : ExtendedRefusal

    data object PumpStopped : ExtendedRefusal

    /** The pump does not know its insulin level, or has none. */
    data object NoInsulin : ExtendedRefusal

    /** The pump holds [levelCentiUnits], less than asked for. */
    data class AboveLevel(val levelCentiUnits: Long) : ExtendedRefusal

    /** The slow block is not idle: a square or combination bolus runs. */
    data object SlowBolusRunning : ExtendedRefusal

    /** AAPS counts an extended bolus now, of any pump. */
    data object AapsCountsOne : ExtendedRefusal
}

/** How a start of an extended bolus ended. Amounts are in centi-units of pump insulin. */
sealed interface ExtendedStartOutcome {

    /** The pump accepted the write. */
    data object Started : ExtendedStartOutcome

    /** The pump refused the write, or it never went out: the pump gives nothing, and AAPS counts nothing for it. */
    data class NotStarted(val reason: String) : ExtendedStartOutcome

    /** The pump may run it. AAPS counts [centiUnits] over [minutes] until the pump's history settles it. */
    data class StartUnknown(val reason: String, val centiUnits: Int, val minutes: Int) : ExtendedStartOutcome

    data class Refused(val refusal: ExtendedRefusal) : ExtendedStartOutcome

    /** AAPS took no record of it, so it was not sent. */
    data object NotRecorded : ExtendedStartOutcome

    /** Status or history could not be read before anything was sent. */
    data class NotRead(val reason: String) : ExtendedStartOutcome

    /** The driver was stopped, the pump forgotten or the key changed before anything was sent. */
    data object Abandoned : ExtendedStartOutcome

    val success: Boolean get() = this is Started
}

/** How a cancel of the extended bolus ended. [holdsRunning]: AAPS still counts one as running after the command's history read. */
sealed interface ExtendedCancelOutcome {

    /** The pump accepted the cancel of its slow block. */
    data class Stopped(val holdsRunning: Boolean) : ExtendedCancelOutcome

    /** The slow block was idle, so nothing was sent. */
    data class NothingRunning(val holdsRunning: Boolean) : ExtendedCancelOutcome

    /** The pump refused the cancel, or it never went out: what ran still runs. */
    data class NotStopped(val reason: String) : ExtendedCancelOutcome

    /** The cancel may have gone out and may have stopped it. */
    data class StopUnknown(val reason: String) : ExtendedCancelOutcome

    /** The bolus status could not be read; nothing was sent. */
    data class NotRead(val reason: String) : ExtendedCancelOutcome

    /** No pump, no usable key, or the driver changed before anything was sent. */
    data object Abandoned : ExtendedCancelOutcome

    val success: Boolean get() = this is Stopped || this is NothingRunning
}

/**
 * The start and the cancel of a square bolus, run by the command queue on a link it opened. The start records the
 * request in AAPS before it sends it once; the pump's history settles that record. The cancel stops any square or
 * combination bolus, whoever started it: the pump has one slow block and the cancel names no bolus. AAPS's records of
 * what the pump gave change only from its history.
 */
class YpsoExtendedBoluses(
    private val driver: YpsoPumpDriver,
    private val records: ExtendedRecords,
    private val ledger: YpsoHistoryLedger,
    private val readHistory: suspend (serial: String) -> HistoryOutcome,
    private val holdsRunning: suspend (serial: String) -> Boolean,
    private val countsOne: suspend () -> Boolean,
    private val serial: () -> String?,
    private val aapsLogger: AAPSLogger,
    private val now: () -> Long,
    private val pause: suspend (Long) -> Unit
) {

    /** [units] of pump insulin over [minutes], rounded to the pump's step as the protocol rounds it. */
    suspend fun start(units: Double, minutes: Int): ExtendedStartOutcome {
        val centiUnits = (YpsoAmounts.bolusCentiUnits(units) as? YpsoEncoding.Ok)?.value
        val body = centiUnits?.let { (YpsoCommands.extendedBolus(it, minutes) as? YpsoEncoding.Ok)?.value }
        if (centiUnits == null || body == null) return ExtendedStartOutcome.Refused(ExtendedRefusal.OutOfRange(units, minutes))
        val pump = serial() ?: return ExtendedStartOutcome.Refused(ExtendedRefusal.NoPump)
        val start = driver.beginCommand() ?: return ExtendedStartOutcome.Refused(ExtendedRefusal.NoPump)
        val status = when (val read = driver.readStatus()) {
            is StatusRead.Read -> read.status
            else               -> return ExtendedStartOutcome.NotRead(read.toString())
        }
        val slow = driver.readBolusStatus()?.slow ?: return ExtendedStartOutcome.NotRead("bolus status not read")
        if (!driver.isCurrent(start)) return ExtendedStartOutcome.Abandoned
        refusal(status, slow, centiUnits)?.let { return ExtendedStartOutcome.Refused(it) }
        // The start record is settled against a row the ledger saw before it: a pump paired, or its ring renewed, since
        // history was last read has none yet.
        if (ledger.newest(pump) == null) {
            val read = readHistory(pump)
            if (!driver.isCurrent(start)) return ExtendedStartOutcome.Abandoned
            if (ledger.newest(pump) == null) return ExtendedStartOutcome.NotRead("history: $read")
        }
        val sentAt = now()
        if (!records.write(pump, centiUnits, minutes, sentAt)) return ExtendedStartOutcome.NotRecorded
        val written = try {
            driver.writeCommand(start, YpsoCharacteristic.BOLUS_START_STOP, body)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            EncryptedWrite.Unknown("failed: ${e.javaClass.simpleName}")
        } finally {
            // Every later read in this process then scans after a started bolus's row is written.
            pause(BolusRecords.START_SHOWS_MILLIS)
        }
        val outcome = when (written) {
            EncryptedWrite.Accepted                               -> ExtendedStartOutcome.Started
            is EncryptedWrite.Unknown, EncryptedWrite.KeyRejected -> ExtendedStartOutcome.StartUnknown(written.toString(), centiUnits, minutes)
            else                                                  -> {
                records.remove(pump, sentAt)
                ExtendedStartOutcome.NotStarted(if (written is EncryptedWrite.Refused) "refused with ${written.status.code}" else "not sent: $written")
            }
        }
        aapsLogger.info(LTag.PUMP, "YpsoPump extended bolus of $centiUnits cU over $minutes min: $outcome")
        return outcome
    }

    private suspend fun refusal(status: SystemStatus, slow: SlowBolus, centiUnits: Int): ExtendedRefusal? {
        val level = (status.reservoir as? Reservoir.Level)?.centiUnits
        return when {
            driver.restartSeen              -> ExtendedRefusal.RestartNotAcknowledged
            status.mode != PumpMode.RUNNING -> ExtendedRefusal.PumpStopped
            level == null || level <= 0     -> ExtendedRefusal.NoInsulin
            slow.state != BolusState.IDLE   -> ExtendedRefusal.SlowBolusRunning
            level < centiUnits              -> ExtendedRefusal.AboveLevel(level)
            countsOne()                     -> ExtendedRefusal.AapsCountsOne
            else                            -> null
        }
    }

    suspend fun cancel(): ExtendedCancelOutcome {
        val pump = serial() ?: return ExtendedCancelOutcome.Abandoned
        val start = driver.beginCommand() ?: return ExtendedCancelOutcome.Abandoned
        // What the pump answers to a cancel of an idle slow block is not known, and an unknown answer closes the link.
        val slow = driver.readBolusStatus()?.slow ?: return ExtendedCancelOutcome.NotRead("bolus status not read")
        // A restart is acknowledged by a status and a history read under its counter; until then no command goes out.
        val restartRead = if (driver.restartSeen) {
            driver.readStatus()
            readHistory(pump)
        } else null
        if (!driver.isCurrent(start)) return ExtendedCancelOutcome.Abandoned
        if (slow.state == BolusState.IDLE) {
            if (restartRead == null) readHistory(pump)
            return ExtendedCancelOutcome.NothingRunning(holdsRunning(pump)).also { aapsLogger.info(LTag.PUMP, "YpsoPump extended bolus cancel: $it") }
        }
        val written = driver.writeCommand(start, YpsoCharacteristic.BOLUS_START_STOP, YpsoCommands.cancelBolus(BolusBlock.SLOW))
        val outcome = when (written) {
            EncryptedWrite.Accepted                               -> {
                pause(BolusRecords.START_SHOWS_MILLIS)
                readHistory(pump)
                ExtendedCancelOutcome.Stopped(holdsRunning(pump))
            }

            is EncryptedWrite.Unknown, EncryptedWrite.KeyRejected -> ExtendedCancelOutcome.StopUnknown(written.toString())
            is EncryptedWrite.Refused                             -> ExtendedCancelOutcome.NotStopped("refused with ${written.status.code}")
            else                                                  -> ExtendedCancelOutcome.NotStopped("not sent: $written")
        }
        aapsLogger.info(LTag.PUMP, "YpsoPump extended bolus cancel of block ${slow.sequence}: $outcome")
        return outcome
    }
}
