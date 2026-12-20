package app.aaps.pump.ypsopump.driver

import java.time.LocalDateTime

/** Why the pump clock was not set. */
enum class ClockSyncRefusal {

    /** No pump, no usable key, or the driver is stopped. */
    NoPump,

    /** The pump restarted and its history has not been read since. */
    RestartNotAcknowledged,

    /** A bolus or temporary basal is running; the pump clock is left alone. */
    DeliveryRunning
}

/** How setting the pump clock ended. */
sealed interface ClockSyncOutcome {

    /** The pump clock was already within a minute of the phone's wall clock. */
    data object AlreadyRight : ClockSyncOutcome

    /** Time and date were written and read back matching the phone's wall clock. */
    data class Synced(val wall: LocalDateTime) : ClockSyncOutcome

    data class Refused(val refusal: ClockSyncRefusal) : ClockSyncOutcome

    /** Status, bolus status or the pump clock could not be read before anything was written. */
    data class NotRead(val reason: String) : ClockSyncOutcome

    /** The time write was refused or never went out; nothing was written. */
    data class Failed(val reason: String) : ClockSyncOutcome

    /** A write may have taken effect; status and history must be read to settle the pump's state. */
    data class Unknown(val reason: String) : ClockSyncOutcome

    /** The driver was stopped, the pump forgotten or the key changed before anything was written. */
    data object Abandoned : ClockSyncOutcome

    val success: Boolean get() = this is AlreadyRight || this is Synced
}
