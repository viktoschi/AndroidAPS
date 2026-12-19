package app.aaps.pump.ypsopump.bolus

import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.pump.ypsopump.driver.YpsoPumpDriver
import app.aaps.pump.ypsopump.history.HistoryOutcome
import app.aaps.pump.ypsopump.link.EncryptedWrite
import app.aaps.pump.ypsopump.protocol.BolusBlock
import app.aaps.pump.ypsopump.protocol.BolusState
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic
import app.aaps.pump.ypsopump.protocol.YpsoCommands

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
 * The cancel of a square or combination bolus, whoever started it, run by the command queue on a link it opened. The
 * pump has one slow block and the cancel names no bolus. AAPS's records change only from the pump's history.
 */
class YpsoExtendedBoluses(
    private val driver: YpsoPumpDriver,
    private val readHistory: suspend (serial: String) -> HistoryOutcome,
    private val holdsRunning: suspend (serial: String) -> Boolean,
    private val serial: () -> String?,
    private val aapsLogger: AAPSLogger,
    private val pause: suspend (Long) -> Unit
) {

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
