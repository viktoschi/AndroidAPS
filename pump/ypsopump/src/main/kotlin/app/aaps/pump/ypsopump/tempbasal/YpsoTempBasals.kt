package app.aaps.pump.ypsopump.tempbasal

import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.pump.PumpSync
import app.aaps.pump.ypsopump.basal.ProfileCheck
import app.aaps.pump.ypsopump.driver.CommandStart
import app.aaps.pump.ypsopump.driver.YpsoPumpDriver
import app.aaps.pump.ypsopump.history.YpsoHistorySync
import app.aaps.pump.ypsopump.link.EncryptedWrite
import app.aaps.pump.ypsopump.link.StatusRead
import app.aaps.pump.ypsopump.protocol.PumpMode
import app.aaps.pump.ypsopump.protocol.Reservoir
import app.aaps.pump.ypsopump.protocol.SystemStatus
import app.aaps.pump.ypsopump.protocol.YpsoCharacteristic
import app.aaps.pump.ypsopump.protocol.YpsoCommands
import app.aaps.pump.ypsopump.protocol.YpsoEncoding
import app.aaps.pump.ypsopump.protocol.YpsoLimits
import java.time.ZoneId
import kotlin.math.ceil

/** Why a temporary basal was not sent. Nothing went to the pump. */
sealed interface Refusal {

    /** A percent or a duration the pump does not take. */
    data class OutOfRange(val percent: Int, val minutes: Int) : Refusal

    /** U/h that need more than the pump's highest percent of its rate now. */
    data class AboveLimit(val percent: Long) : Refusal

    /** No pump, no usable key, or the driver is stopped. */
    data object NoPump : Refusal

    /** No schedule read from the pump is confirmed, or the pump's hour is not known. */
    data object ScheduleNotConfirmed : Refusal

    /** The pump's own rate at its hour is 0, so a percent of it gives nothing. */
    data object NoBaseRate : Refusal

    /** The AAPS profile is not the pump's: AAPS would count a percent against other rates than the pump gives. */
    data class ProfileNotSet(val check: ProfileCheck?) : Refusal

    data object PumpStopped : Refusal

    /** The pump does not know its insulin level, or has none: it delivers nothing. */
    data object NoInsulin : Refusal

    /** The pump restarted and its history has not been read since. */
    data object RestartNotAcknowledged : Refusal

    /** The pump's clock differs from the phone's by more than [YpsoHistorySync.CLOCK_OFF_MILLIS], as its alert says. */
    data object ClockOff : Refusal
}

/** How a temporary basal command ended, as the pump reported it on the link. */
sealed interface TempBasalOutcome {

    /** A status read on the same link showed it running. [stoppedFirst]: the one running before was ended first. */
    data class Started(val percent: Int, val minutes: Int, val stoppedFirst: Boolean) : TempBasalOutcome

    /** The pump already ran it, as read on this link; nothing was sent. */
    data class Kept(val percent: Int, val remainingMinutes: Int) : TempBasalOutcome

    /** A status read after the stop showed none running. [sent]: false when there was nothing to stop or nothing could be sent. */
    data class Stopped(val sent: Boolean) : TempBasalOutcome

    data class Refused(val refusal: Refusal) : TempBasalOutcome

    /** Status could not be read before anything was sent. */
    data class NotRead(val reason: String) : TempBasalOutcome

    /** The pump did not start it. [stoppedFirst] as for [Started]. */
    data class NotStarted(val reason: String, val stoppedFirst: Boolean) : TempBasalOutcome

    /** The pump may or may not have started it; its history will say. [stoppedFirst] as for [Started]. */
    data class StartUnknown(val reason: String, val stoppedFirst: Boolean) : TempBasalOutcome

    /** The pump still runs a temporary basal. */
    data class NotStopped(val reason: String) : TempBasalOutcome

    /** The pump may or may not have stopped it; the next status read will say. */
    data class StopUnknown(val reason: String) : TempBasalOutcome

    /** The driver was stopped, the pump forgotten or the key changed during the command: nothing more was done. */
    data object Abandoned : TempBasalOutcome

    val success: Boolean get() = this is Started || this is Kept || this is Stopped
}

/** What a start needs to know besides the pump's status. */
interface StartChecks {

    /** The check of the profile AAPS last asked about, or null when it asked about none since the start. */
    val profileCheck: ProfileCheck?

}

/**
 * Temporary basal commands, run by the command queue on a link it opened. A start reads status first and decides from
 * what the pump runs; a change is a stop, then a start; every write is followed by a status read on the same link, and
 * the records follow that read. A write is sent once and never again by the driver.
 */
class YpsoTempBasals(
    private val driver: YpsoPumpDriver,
    private val records: TempBasalRecords,
    private val checks: StartChecks,
    private val readStatus: suspend () -> StatusRead,
    private val serial: () -> String?,
    private val aapsLogger: AAPSLogger,
    private val now: () -> Long,
    private val pause: suspend (Long) -> Unit,
    private val zone: () -> ZoneId = ZoneId::systemDefault
) {

    /**
     * [absolute] U/h of pump insulin, as a percent of the pump's own rate at its hour: rounded to the nearest percent,
     * a float error away from a step landing on it and a tie going down. Null when no rate is confirmed or it is 0.
     */
    fun percentOf(absolute: Double): Long? {
        val hour = driver.basal.pumpHour(now()) ?: return null
        val rate = driver.basal.confirmedRate(hour)?.takeIf { it > 0 } ?: return null
        if (!absolute.isFinite() || absolute < 0) return -1
        return ceil(absolute * CENTI * CENTI / rate - 0.5 - TIE_TOLERANCE).toLong()
    }

    /**
     * A request that cannot be sent as a percent, for want of a rate or above the pump's highest percent, is refused as
     * an increase is: it may be one.
     */
    suspend fun setAbsolute(absolute: Double, minutes: Int, enforceNew: Boolean, type: PumpSync.TemporaryBasalType): TempBasalOutcome {
        if (absolute == 0.0) return setPercent(0, minutes, enforceNew, type)
        val hour = driver.basal.pumpHour(now())
        val rate = hour?.let(driver.basal::confirmedRate)
        val percent = percentOf(absolute)
        val refusal = when {
            percent == null       -> if (rate == 0) Refusal.NoBaseRate else Refusal.ScheduleNotConfirmed
            percent > MAX_PERCENT -> Refusal.AboveLimit(percent)
            else                  -> return setPercent(percent.toInt(), minutes, enforceNew, type)
        }
        return onStatus { _, _, status -> TempBasalOutcome.Refused(undeliverable(status) ?: refusal) }
    }

    suspend fun setPercent(percent: Int, minutes: Int, enforceNew: Boolean, type: PumpSync.TemporaryBasalType): TempBasalOutcome {
        if (percent !in 0..MAX_PERCENT || minutes !in YpsoCommands.TEMP_BASAL_MINUTES) return TempBasalOutcome.Refused(Refusal.OutOfRange(percent, minutes))
        return onStatus { pump, start, status -> setPercent(pump, start, status, percent, minutes, enforceNew, type) }
    }

    /** Reads status on the queue's link and goes on with it while the command is current. */
    private suspend fun onStatus(then: suspend (pump: String, start: CommandStart, status: SystemStatus) -> TempBasalOutcome): TempBasalOutcome {
        val pump = serial() ?: return TempBasalOutcome.Refused(Refusal.NoPump)
        val start = driver.beginCommand() ?: return TempBasalOutcome.Refused(Refusal.NoPump)
        val status = when (val read = readStatus()) {
            is StatusRead.Read -> read.status
            else               -> return TempBasalOutcome.NotRead(read.toString())
        }
        if (!driver.isCurrent(start)) return TempBasalOutcome.Abandoned
        return then(pump, start, status)
    }

    private suspend fun setPercent(
        pump: String, start: CommandStart, status: SystemStatus, percent: Int, minutes: Int, enforceNew: Boolean, type: PumpSync.TemporaryBasalType
    ): TempBasalOutcome {
        val running = status.mode == PumpMode.RUNNING && TempBasalRecords.runs(status)
        if (percent == NO_CHANGE) {
            if (running) return stop(pump, start)
            records.noneAt(pump, now())
            return TempBasalOutcome.Stopped(sent = false)
        }
        undeliverable(status)?.let { return TempBasalOutcome.Refused(it) }
        if (percent > NO_CHANGE) increaseRefusal()?.let { return TempBasalOutcome.Refused(it) }
        if (!enforceNew && running && status.tempBasalPercent == percent.toLong() && status.tempBasalMinutesRemaining >= KEEP_MIN_MINUTES)
            return TempBasalOutcome.Kept(percent, status.tempBasalMinutesRemaining.toInt())
        if (running) {
            when (val stopped = stop(pump, start)) {
                is TempBasalOutcome.Stopped -> Unit
                else                        -> return stopped
            }
        }
        return start(pump, start, percent, minutes, type, stoppedFirst = running)
    }

    /** Sent whatever the pump runs: ending a temporary basal returns the pump to its own schedule. */
    suspend fun cancel(): TempBasalOutcome {
        val pump = serial() ?: return TempBasalOutcome.Refused(Refusal.NoPump)
        val start = driver.beginCommand() ?: return TempBasalOutcome.Refused(Refusal.NoPump)
        return stop(pump, start)
    }

    /** What keeps any start from being sent or from meaning anything, a reduction included. */
    private fun undeliverable(status: SystemStatus): Refusal? = when {
        driver.restartSeen                                                        -> Refusal.RestartNotAcknowledged
        status.mode != PumpMode.RUNNING                                           -> Refusal.PumpStopped
        (status.reservoir as? Reservoir.Level)?.let { it.centiUnits > 0 } != true -> Refusal.NoInsulin
        else                                                                      -> null
    }

    /**
     * What keeps an increase from being sent: AAPS may miss insulin the pump gives, or count a percent against other
     * rates. None of it keeps a reduction from being sent. The percent is of the pump's rate at the pump's hour and
     * AAPS counts it by the phone's hour: with the clocks off, the two hours differ for that much of every hour.
     * The clock is compared as the alert compares it, carried to now and in the phone's zone now.
     */
    private fun increaseRefusal(): Refusal? {
        val at = now()
        val wall = driver.basal.pumpWallClock(at)
        val rate = wall?.hour?.let(driver.basal::confirmedRate)
        val clockOff = wall != null && YpsoHistorySync.isClockOff(YpsoHistorySync.clockAheadMillis(wall, at, zone()))
        return when {
            rate == null                                                      -> Refusal.ScheduleNotConfirmed
            rate == 0                                                         -> Refusal.NoBaseRate
            clockOff                                                          -> Refusal.ClockOff
            checks.profileCheck != ProfileCheck.Set                           -> Refusal.ProfileNotSet(checks.profileCheck)
            else                                                              -> null
        }
    }

    private suspend fun stop(pump: String, start: CommandStart): TempBasalOutcome {
        val sentAt = now()
        val written = driver.writeCommand(start, YpsoCharacteristic.TEMP_BASAL_START_STOP, YpsoCommands.stopTempBasal())
        val answeredAt = now()
        if (written is EncryptedWrite.Unknown || written == EncryptedWrite.KeyRejected) return TempBasalOutcome.StopUnknown(written.toString())
        val sent = written == EncryptedWrite.Accepted
        if (sent) pause(STATUS_SETTLE_MILLIS)
        val check = readStatus()
        if (!driver.isCurrent(start)) return TempBasalOutcome.Abandoned
        val status = (check as? StatusRead.Read)?.status
            ?: return if (sent) TempBasalOutcome.StopUnknown("check: $check") else TempBasalOutcome.NotStopped("$written; check: $check")
        if (status.mode == PumpMode.RUNNING && TempBasalRecords.runs(status)) return TempBasalOutcome.NotStopped(if (sent) "the pump still runs ${status.tempBasalPercent} %" else written.toString())
        if (sent) records.stopped(pump, sentAt, answeredAt) else records.noneAt(pump, now())
        aapsLogger.info(LTag.PUMP, "YpsoPump temporary basal stopped; sent: $written")
        return TempBasalOutcome.Stopped(sent)
    }

    private suspend fun start(pump: String, start: CommandStart, percent: Int, minutes: Int, type: PumpSync.TemporaryBasalType, stoppedFirst: Boolean): TempBasalOutcome {
        val body = (YpsoCommands.startTempBasal(percent, minutes) as? YpsoEncoding.Ok)?.value
            ?: return TempBasalOutcome.Refused(Refusal.OutOfRange(percent, minutes))
        if (!driver.isCurrent(start)) return TempBasalOutcome.Abandoned
        val id = records.sending(pump, percent, minutes, type, now())
        val written = driver.writeCommand(start, YpsoCharacteristic.TEMP_BASAL_START_STOP, body)
        val outcome = when (written) {
            EncryptedWrite.Accepted -> {
                pause(STATUS_SETTLE_MILLIS)
                val check = readStatus()
                val status = (check as? StatusRead.Read)?.status
                when {
                    !driver.isCurrent(start) -> TempBasalOutcome.Abandoned
                    status == null           -> TempBasalOutcome.StartUnknown("check: $check", stoppedFirst)
                    shows(status, percent, minutes) -> TempBasalOutcome.Started(percent, minutes, stoppedFirst)
                    else                     -> TempBasalOutcome.NotStarted("the pump runs ${status.tempBasalPercent} % for ${status.tempBasalMinutesRemaining} min", stoppedFirst)
                }
            }

            is EncryptedWrite.Refused -> {
                readStatus()
                if (driver.isCurrent(start)) TempBasalOutcome.NotStarted("refused with ${written.status.code}", stoppedFirst) else TempBasalOutcome.Abandoned
            }

            is EncryptedWrite.Unknown, EncryptedWrite.KeyRejected -> TempBasalOutcome.StartUnknown(written.toString(), stoppedFirst)
            else                      -> TempBasalOutcome.NotStarted("not sent: $written", stoppedFirst)
        }
        if (outcome is TempBasalOutcome.Started) records.started(pump, id) else records.withdrawn(pump, id)
        aapsLogger.info(LTag.PUMP, "YpsoPump temporary basal $percent % for $minutes min: $written, $outcome")
        return outcome
    }

    /** The pump runs [percent] for at most [minutes]; remaining minutes may already read one or two below. */
    private fun shows(status: SystemStatus, percent: Int, minutes: Int): Boolean =
        status.mode == PumpMode.RUNNING && status.tempBasalPercent == percent.toLong() &&
            status.tempBasalMinutesRemaining in (minutes - STARTED_SLACK_MINUTES).toLong()..minutes.toLong()

    companion object {

        const val MAX_PERCENT = YpsoLimits.TEMP_BASAL_MAX_PERCENT
        private const val NO_CHANGE = 100
        private const val CENTI = 100.0
        private const val TIE_TOLERANCE = 1e-9

        /**
         * Chosen: a change over Bluetooth shows in status within one second, the document says; the margin covers the
         * transit of the answer to the write.
         */
        const val STATUS_SETTLE_MILLIS = 1_500L

        /** Chosen: the remaining minutes a check may read below the request, one by the document and one for the pause. */
        const val STARTED_SLACK_MINUTES = 2

        /** Chosen, as upstream's Dana drivers keep one with more than 4 minutes left: what keeps a temporary basal running. */
        const val KEEP_MIN_MINUTES = 5L
    }
}
