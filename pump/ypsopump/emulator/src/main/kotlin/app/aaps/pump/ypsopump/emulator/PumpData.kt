package app.aaps.pump.ypsopump.emulator

import app.aaps.core.interfaces.pump.emulator.EmulatorSpeed
import app.aaps.pump.ypsopump.protocol.BasalProgram
import app.aaps.pump.ypsopump.protocol.PumpMode
import java.io.Serializable
import kotlin.math.min

internal class HistoryEntry(
    val pumpSeconds: Long,
    var type: Int,
    var value1: Int,
    var value2: Int,
    var value3: Int,
    val sequence: Long
) : Serializable

internal enum class BolusKind { STANDARD, SQUARE, COMBINATION }

/**
 * Amounts in centi-units, times on the phone clock. A standard bolus stops at [deliverable], what the count held when
 * it began, when that is below its total.
 */
internal class RunningBolus(
    val sequence: Long,
    val kind: BolusKind,
    val total: Int,
    val immediate: Int,
    val minutes: Int,
    val startedAt: Long,
    val msPerUnit: Long,
    val notifies: Boolean,
    val deliverable: Int = immediate
) : Serializable {

    val empties: Boolean get() = deliverable < immediate

    // One square bolus of 100 cU gave 9 at once; how the portion scales with amount and duration is not known.
    private val firstPortion: Int get() = if (kind == BolusKind.SQUARE) total * SQUARE_FIRST_PORTION_PERCENT / 100 else 0

    private val stepped: Int get() = total - immediate - firstPortion

    val immediateEndsAt: Long get() = startedAt + (deliverable * msPerUnit + CENTI - 1) / CENTI

    val endsAt: Long get() = maxOf(immediateEndsAt, startedAt + minutes * MS_PER_MINUTE)

    fun immediateGiven(at: Long): Int = min(deliverable.toLong(), (at - startedAt).coerceAtLeast(0) * CENTI / msPerUnit).toInt()

    /** In [EXTENDED_STEPS] equal steps, one at the end of each step's share of the duration. */
    fun extendedGiven(at: Long): Int {
        if (minutes == 0) return 0
        val steps = min(EXTENDED_STEPS.toLong(), (at - startedAt).coerceAtLeast(0) * EXTENDED_STEPS / (minutes * MS_PER_MINUTE)).toInt()
        return firstPortion + stepped * steps / EXTENDED_STEPS
    }

    fun given(at: Long): Int = immediateGiven(at) + extendedGiven(at)

    fun elapsedMinutes(at: Long): Int = min(minutes.toLong(), (at - startedAt).coerceAtLeast(0) / MS_PER_MINUTE).toInt()

    private companion object {

        const val SQUARE_FIRST_PORTION_PERCENT = 9
        const val EXTENDED_STEPS = 10
    }
}

/** A standard bolus that ended at [endedAt] having given [given]: status shows it for a moment longer. */
internal class EndedBolus(val bolus: RunningBolus, val given: Int, val endedAt: Long) : Serializable

internal class TempBasal(val sequence: Long, val percent: Int, val minutes: Int, val startedAt: Long) : Serializable {

    val endsAt: Long get() = startedAt + minutes * MS_PER_MINUTE

    fun elapsedMinutes(at: Long): Int = min(minutes.toLong(), (at - startedAt).coerceAtLeast(0) / MS_PER_MINUTE).toInt()
}

/** A notification the pump sends at [dueAt] on the phone clock, if a phone listens then. */
internal class Notification(val dueAt: Long, val value: ByteArray) : Serializable

/** Everything the pump holds, and the phone's bond with it. Saved whole by [YpsoPumpEmulator.saveState]. */
internal class PumpData(
    val serial: String,
    val address: String,
    var key: ByteArray,
    var keyAccepted: Boolean,
    var bonded: Boolean,
    var rebootCounter: Long,
    var readCounter: Long,
    var writeCounter: Long,
    var mode: PumpMode,
    /** Centi-units; null when the pump does not know its level. */
    var reservoir: Double?,
    var batteryBars: Int,
    val programA: IntArray,
    val programB: IntArray,
    var activeProgram: BasalProgram,
    /** The pump's wall clock in ms since 2000-01-01 at [phoneAtAnchor]; it runs at the phone clock's rate. */
    var pumpAtAnchor: Long,
    var phoneAtAnchor: Long,
    var pumpDay: Long,
    val history: ArrayList<HistoryEntry>,
    /** Alarm ring, oldest first; index 0 a read selector shows is the newest, at the list's end. */
    val alarmHistory: ArrayList<HistoryEntry>,
    /** System history ring, oldest first; index 0 a read selector shows is the newest, at the list's end. */
    val systemHistory: ArrayList<HistoryEntry>,
    var nextSequence: Long,
    var eventIndex: Int,
    var settingSelector: Long,
    var alarmIndex: Int,
    var systemHistoryIndex: Int,
    var fast: RunningBolus?,
    var slow: RunningBolus?,
    var tempBasal: TempBasal?,
    var fastEnded: EndedBolus?,
    var settledAt: Long,
    var notificationCounter: Int,
    val delivered: ArrayList<Double>,
    var commands: Int,
    val extendedRead: ArrayList<ByteArray>,
    var speed: EmulatorSpeed,
    val outbox: ArrayList<Notification>
) : Serializable {

    fun program(program: BasalProgram): IntArray = if (program == BasalProgram.A) programA else programB
}

internal const val CENTI = 100L
internal const val MS_PER_MINUTE = 60_000L
