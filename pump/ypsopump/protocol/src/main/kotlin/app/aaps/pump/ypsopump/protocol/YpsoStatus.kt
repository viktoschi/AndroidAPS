package app.aaps.pump.ypsopump.protocol

enum class PumpMode(val wire: Int) {

    STOPPED(3),
    RUNNING(10)
}

sealed interface Reservoir {

    data class Level(val centiUnits: Long) : Reservoir

    /** The pump does not know its level, and delivers no insulin until it does. */
    data object Unknown : Reservoir
}

data class SystemStatus(
    val mode: PumpMode,
    val reservoir: Reservoir,
    val batteryBars: Int,
    val basalCentiUnitsPerHour: Long,
    val tempBasalPercent: Long,
    val tempBasalMinutesRemaining: Long
)

enum class BolusState(val wire: Int) {

    IDLE(0),
    DELIVERING(1),

    // Seen on either block in the one read after its bolus was cancelled on the pump's screen, and on the slow block
    // while a standard bolus ran beside a combination bolus's extended part: the pump still carries the bolus, but it
    // does not deliver it.
    SUSPENDED(2),

    // The immediate part of a combination bolus has finished; its extended part continues on the slow block.
    IMMEDIATE_PART_FINISHED(3),

    /** The block still carries its bolus, or its last state before it clears; nothing is delivered any more. */
    FINISHED(4);

    /** A block in this state still carries a bolus that has not finished. */
    val active: Boolean get() = this != IDLE && this != FINISHED
}

data class FastBolus(val state: BolusState, val sequence: Long, val injectedCentiUnits: Long, val totalCentiUnits: Long)

data class SlowBolus(
    val state: BolusState,
    val sequence: Long,
    val injectedCentiUnits: Long,
    val totalCentiUnits: Long,
    val immediateInjectedCentiUnits: Long,
    val immediateTotalCentiUnits: Long,
    val minutesElapsed: Long,
    val minutesProgrammed: Long
)

data class BolusStatus(val fast: FastBolus, val slow: SlowBolus)

enum class NotifiedState(val wire: Int) {

    IDLE(0),
    STARTED(1),
    ENDED(4)
}

data class BolusNotification(val fastState: NotifiedState, val fastSequence: Long, val slowState: NotifiedState, val slowSequence: Long)

object YpsoStatus {

    const val SYSTEM_STATUS_SIZE = 20
    const val BOLUS_STATUS_SIZE = 44
    const val NOTIFICATION_SIZE = 13
    private const val LEVEL_UNKNOWN = 0xFFFFFFFFL

    /** Takes the opened body: 18 bytes and the checksum. */
    fun decodeSystemStatus(body: ByteArray): YpsoDecoding<SystemStatus> = YpsoChecksum.strip(body, SYSTEM_STATUS_SIZE).then { b ->
        val mode = PumpMode.entries.firstOrNull { it.wire == b.u8(0) }
        val reservoir = b.u32le(1)
        val battery = b.u8(5)
        val basal = b.u32le(6)
        val percent = b.u32le(10)
        val remaining = b.u32le(14)
        when {
            mode == null                                         -> YpsoDecoding.NotUnderstood("mode ${b.u8(0)}")
            reservoir != LEVEL_UNKNOWN && reservoir > YpsoLimits.RESERVOIR_MAX_CENTI_UNITS -> YpsoDecoding.NotUnderstood("reservoir $reservoir cU")
            battery !in 0..5                                     -> YpsoDecoding.NotUnderstood("battery $battery bars")
            basal > YpsoLimits.STATUS_BASAL_MAX_CENTI_UNITS_PER_HOUR -> YpsoDecoding.NotUnderstood("basal $basal cU/h")
            mode == PumpMode.STOPPED && basal != 0L              -> YpsoDecoding.NotUnderstood("basal $basal cU/h in Stop")
            percent !in YpsoCommands.TEMP_BASAL_PERCENT          -> YpsoDecoding.NotUnderstood("temporary basal $percent %")
            remaining > YpsoCommands.TEMP_BASAL_MINUTES.last     -> YpsoDecoding.NotUnderstood("temporary basal $remaining min remaining")
            else                                                 -> YpsoDecoding.Ok(
                SystemStatus(
                    mode = mode,
                    reservoir = if (reservoir == LEVEL_UNKNOWN) Reservoir.Unknown else Reservoir.Level(reservoir),
                    batteryBars = battery,
                    basalCentiUnitsPerHour = basal,
                    tempBasalPercent = percent,
                    tempBasalMinutesRemaining = remaining
                )
            )
        }
    }

    /** Takes the opened body: 42 bytes and the checksum. */
    fun decodeBolusStatus(body: ByteArray): YpsoDecoding<BolusStatus> = YpsoChecksum.strip(body, BOLUS_STATUS_SIZE).then { b ->
        val fast = BolusState.entries.firstOrNull { it.wire == b.u8(0) && it != BolusState.IMMEDIATE_PART_FINISHED }
        val slow = BolusState.entries.firstOrNull { it.wire == b.u8(13) }
        val amounts = listOf(5 to 9, 18 to 22, 26 to 30).map { (injected, total) -> b.u32le(injected) to b.u32le(total) }
        when {
            fast == null -> YpsoDecoding.NotUnderstood("fast block status ${b.u8(0)}")
            slow == null -> YpsoDecoding.NotUnderstood("slow block status ${b.u8(13)}")
            amounts.any { (injected, total) -> total > YpsoLimits.BOLUS_STATUS_MAX_CENTI_UNITS || injected > total } ->
                YpsoDecoding.NotUnderstood("bolus amounts $amounts cU")

            b.u32le(38) > YpsoLimits.BOLUS_STATUS_MAX_MINUTES || b.u32le(34) > b.u32le(38) ->
                YpsoDecoding.NotUnderstood("bolus minutes ${b.u32le(34)} of ${b.u32le(38)}")

            else         -> YpsoDecoding.Ok(
                BolusStatus(
                    FastBolus(fast, b.u32le(1), b.u32le(5), b.u32le(9)),
                    SlowBolus(slow, b.u32le(14), b.u32le(18), b.u32le(22), b.u32le(26), b.u32le(30), b.u32le(34), b.u32le(38))
                )
            )
        }
    }

    /** Takes the notification as received; it is not encrypted. */
    fun decodeBolusNotification(value: ByteArray): YpsoDecoding<BolusNotification> = YpsoChecksum.strip(value, NOTIFICATION_SIZE).then { b ->
        val fast = NotifiedState.entries.firstOrNull { it.wire == b.u8(0) }
        val slow = NotifiedState.entries.firstOrNull { it.wire == b.u8(5) }
        when {
            fast == null -> YpsoDecoding.NotUnderstood("fast block notification status ${b.u8(0)}")
            slow == null -> YpsoDecoding.NotUnderstood("slow block notification status ${b.u8(5)}")
            else         -> YpsoDecoding.Ok(BolusNotification(fast, b.u32le(1), slow, b.u32le(6)))
        }
    }
}
