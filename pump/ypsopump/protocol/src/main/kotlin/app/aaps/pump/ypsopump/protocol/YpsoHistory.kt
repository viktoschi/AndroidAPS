package app.aaps.pump.ypsopump.protocol

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime

/** [pumpSeconds] count from 2000-01-01 00:00:00 on the pump's own wall clock, not UTC. */
data class HistoryRow(
    val pumpSeconds: Long,
    val type: Int,
    val value1: Int,
    val value2: Int,
    val value3: Int,
    val sequence: Long,
    val ringIndex: Int
) {

    val pumpWallClock: LocalDateTime get() = PUMP_EPOCH.plusSeconds(pumpSeconds)

    companion object {

        val PUMP_EPOCH: LocalDateTime = LocalDateTime.of(2000, 1, 1, 0, 0)
    }
}

enum class RunningBolusKind { STANDARD, EXTENDED, COMBINATION }

enum class HistoryAlarm {
    BATTERY_REMOVED, BATTERY_EMPTY, REUSABLE_ERROR, NO_CARTRIDGE, CARTRIDGE_EMPTY, OCCLUSION, AUTO_STOP, LIPO_DISCHARGED,
    BATTERY_REJECTED
}

sealed interface HistoryEvent {

    data class StandardBolusDone(val deliveredCentiUnits: Int) : HistoryEvent
    data class ExtendedBolusDone(val deliveredCentiUnits: Int, val elapsedMinutes: Int) : HistoryEvent
    data class CombinationBolusDone(val deliveredCentiUnits: Int, val immediateCentiUnits: Int, val minutes: Int) : HistoryEvent
    data class BolusRunning(val kind: RunningBolusKind) : HistoryEvent
    data class TempBasalStarted(val percent: Int, val requestedMinutes: Int) : HistoryEvent
    data class TempBasalEnded(val percent: Int, val elapsedMinutes: Int) : HistoryEvent
    data object PumpStopped : HistoryEvent
    data object PumpRunning : HistoryEvent
    data class DateSet(val date: LocalDate) : HistoryEvent
    data class TimeSet(val time: LocalTime) : HistoryEvent
    data object PrimingFinished : HistoryEvent
    data class CannulaPrimingFinished(val centiUnits: Int, val motionStatus: Int) : HistoryEvent
    data object RewindFinished : HistoryEvent
    data class DailyTotalInsulin(val centiUnits: Long) : HistoryEvent
    data object BatteryRemoved : HistoryEvent
    data class DeliveryStatusChanged(val active: Boolean) : HistoryEvent
    /** [value1] to [value3] are the parameters the alarm carries; alarms without parameters leave them 0. */
    data class Alarm(val alarm: HistoryAlarm, val value1: Int = 0, val value2: Int = 0, val value3: Int = 0) : HistoryEvent
    data class ProgramChanged(val program: BasalProgram) : HistoryEvent
}

/** The alarm and system history rings, whose rows share the event row layout. */
enum class HistoryRing(
    val count: YpsoCharacteristic,
    val index: YpsoCharacteristic,
    val value: YpsoCharacteristic,
    val size: Int
) {

    ALARM(YpsoCharacteristic.ALARM_COUNT, YpsoCharacteristic.ALARM_INDEX, YpsoCharacteristic.ALARM_VALUE, YpsoLimits.ALARM_RING_SIZE),
    SYSTEM(YpsoCharacteristic.SYSTEM_HISTORY_COUNT, YpsoCharacteristic.SYSTEM_HISTORY_INDEX, YpsoCharacteristic.SYSTEM_HISTORY_VALUE, YpsoLimits.SYSTEM_RING_SIZE);

    fun select(index: Int): YpsoEncoding<ByteArray> = when (this) {
        ALARM  -> YpsoCommands.selectAlarm(index)
        SYSTEM -> YpsoCommands.selectSystemHistory(index)
    }
}

object YpsoHistory {

    const val ROW_SIZE = 19

    fun decodeCount(body: ByteArray): YpsoDecoding<Long> = YpsoSafeVariable.decode(body)

    /** Reading the index characteristic returns the current index. */
    fun decodeIndex(body: ByteArray): YpsoDecoding<Long> = YpsoSafeVariable.decode(body)

    /** Event, alarm and system history rows share this layout. */
    fun decodeRow(body: ByteArray): YpsoDecoding<HistoryRow> = YpsoChecksum.strip(body, ROW_SIZE).then { b ->
        YpsoDecoding.Ok(HistoryRow(b.u32le(0), b.u8(4), b.u16le(5), b.u16le(7), b.u16le(9), b.u32le(11), b.u16le(15)))
    }

    /** Only types and values observed on a pump are classified; every other type is [YpsoDecoding.NotUnderstood]. */
    fun classify(row: HistoryRow): YpsoDecoding<HistoryEvent> = with(row) {
        when (type) {
            2    -> bounded(amount = value1) { HistoryEvent.StandardBolusDone(value1) }
            3    -> bounded(amount = value1, minutes = value2) { HistoryEvent.ExtendedBolusDone(value1, value2) }
            18   -> if (value2 > value1) YpsoDecoding.NotUnderstood("combination with immediate $value2 above total $value1")
            else bounded(amount = value1, minutes = value3) { HistoryEvent.CombinationBolusDone(value1, value2, value3) }
            19   -> ok(HistoryEvent.BolusRunning(RunningBolusKind.STANDARD))
            1    -> ok(HistoryEvent.BolusRunning(RunningBolusKind.EXTENDED))
            17   -> ok(HistoryEvent.BolusRunning(RunningBolusKind.COMBINATION))
            9    -> bounded(percent = value1, minutes = value2) { HistoryEvent.TempBasalStarted(value1, value2) }
            10   -> bounded(percent = value1, minutes = value2) { HistoryEvent.TempBasalEnded(value1, value2) }
            14   -> when (value1.toLong()) {
                PumpMode.STOPPED.wire.toLong() -> ok(HistoryEvent.PumpStopped)
                PumpMode.RUNNING.wire.toLong() -> ok(HistoryEvent.PumpRunning)
                else                           -> YpsoDecoding.NotUnderstood("type 14 with value $value1")
            }

            12   -> if (2000 + value3 !in YpsoLimits.PUMP_YEARS) YpsoDecoding.NotUnderstood("date set to year ${2000 + value3}")
            else calendar("date set to $value1.$value2.${2000 + value3}") { HistoryEvent.DateSet(LocalDate.of(2000 + value3, value2, value1)) }
            13   -> calendar("time set to $value1:$value2:$value3") { HistoryEvent.TimeSet(LocalTime.of(value1, value2, value3)) }
            6    -> BasalProgram.entries.firstOrNull { it.wire == value1.toLong() }?.takeIf { value2 == 0 && value3 == 0 }
                ?.let { ok(HistoryEvent.ProgramChanged(it)) } ?: YpsoDecoding.NotUnderstood("type 6 with values $value1 $value2 $value3")

            4    -> ok(HistoryEvent.PrimingFinished)
            25   -> bounded(amount = value1) { HistoryEvent.CannulaPrimingFinished(value1, value2) }
            16   -> ok(HistoryEvent.RewindFinished)
            23   -> ok(HistoryEvent.DailyTotalInsulin((value2.toLong() shl 16) or value1.toLong()))
            24   -> ok(HistoryEvent.BatteryRemoved)
            150  -> when (value1.toLong()) {
                PumpMode.RUNNING.wire.toLong() -> ok(HistoryEvent.DeliveryStatusChanged(true))
                PumpMode.STOPPED.wire.toLong() -> ok(HistoryEvent.DeliveryStatusChanged(false))
                else                           -> YpsoDecoding.NotUnderstood("type 150 with value $value1")
            }

            100  -> ok(HistoryEvent.Alarm(HistoryAlarm.BATTERY_REMOVED))
            101  -> ok(HistoryEvent.Alarm(HistoryAlarm.BATTERY_EMPTY, value1))
            102  -> ok(HistoryEvent.Alarm(HistoryAlarm.REUSABLE_ERROR, value1, value2, value3))
            103  -> ok(HistoryEvent.Alarm(HistoryAlarm.NO_CARTRIDGE))
            104  -> ok(HistoryEvent.Alarm(HistoryAlarm.CARTRIDGE_EMPTY))
            105  -> ok(HistoryEvent.Alarm(HistoryAlarm.OCCLUSION, value1))
            106  -> ok(HistoryEvent.Alarm(HistoryAlarm.AUTO_STOP))
            107  -> ok(HistoryEvent.Alarm(HistoryAlarm.LIPO_DISCHARGED, value1))
            108  -> ok(HistoryEvent.Alarm(HistoryAlarm.BATTERY_REJECTED, value1))
            else -> YpsoDecoding.NotUnderstood("history type $type")
        }
    }

    private fun ok(event: HistoryEvent): YpsoDecoding<HistoryEvent> = YpsoDecoding.Ok(event)

    private inline fun bounded(amount: Int = 0, percent: Int = 0, minutes: Int = 0, event: () -> HistoryEvent): YpsoDecoding<HistoryEvent> = when {
        amount > YpsoLimits.HISTORY_MAX_CENTI_UNITS -> YpsoDecoding.NotUnderstood("history amount $amount cU")
        percent > YpsoLimits.HISTORY_MAX_PERCENT    -> YpsoDecoding.NotUnderstood("history percent $percent")
        minutes > YpsoLimits.HISTORY_MAX_MINUTES    -> YpsoDecoding.NotUnderstood("history minutes $minutes")
        else                                        -> YpsoDecoding.Ok(event())
    }

    private inline fun calendar(description: String, event: () -> HistoryEvent): YpsoDecoding<HistoryEvent> =
        try {
            YpsoDecoding.Ok(event())
        } catch (_: java.time.DateTimeException) {
            YpsoDecoding.Malformed("impossible $description")
        }
}
