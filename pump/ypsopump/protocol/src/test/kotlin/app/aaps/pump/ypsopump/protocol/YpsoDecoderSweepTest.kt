package app.aaps.pump.ypsopump.protocol

import com.google.common.truth.Truth.assertWithMessage
import org.junit.jupiter.api.Test
import java.time.LocalDate

/**
 * Sets every numeric field of every decoder to 0, its maximum minus one and its maximum. A decoder must either fail
 * or produce a value whose amounts, rates, percents, durations and dates lie within [YpsoLimits].
 */
class YpsoDecoderSweepTest {

    private class Field(val name: String, val offset: Int, val width: Int)

    private enum class Trailer { CHECKSUM, COMPLEMENT, NONE }

    private class Decoder(val name: String, val base: String, val trailer: Trailer, val fields: List<Field>, val decode: (ByteArray) -> YpsoDecoding<*>)

    private val systemStatusFields = listOf(
        Field("mode", 0, 1), Field("reservoir", 1, 4), Field("battery", 5, 1), Field("basal", 6, 4), Field("percent", 10, 4), Field("remaining", 14, 4)
    )
    private val bolusStatusFields = listOf(
        Field("fast status", 0, 1), Field("fast sequence", 1, 4), Field("fast injected", 5, 4), Field("fast total", 9, 4),
        Field("slow status", 13, 1), Field("slow sequence", 14, 4), Field("slow injected", 18, 4), Field("slow total", 22, 4),
        Field("immediate injected", 26, 4), Field("immediate total", 30, 4), Field("elapsed", 34, 4), Field("programmed", 38, 4)
    )
    private val historyFields = listOf(
        Field("seconds", 0, 4), Field("type", 4, 1), Field("value 1", 5, 2), Field("value 2", 7, 2), Field("value 3", 9, 2),
        Field("sequence", 11, 4), Field("index", 15, 2)
    )

    private fun historyBase(type: Int, v1: Int, v2: Int, v3: Int) =
        "78563412" + "%02x".format(type) + listOf(v1, v2, v3).joinToString("") { u32le(it.toLong()).copyOf(2).toHex() } + "efcdab89" + "0000"

    private val decoders = listOf(
        Decoder("system status running", "0a06100000023c0000006400000000000000", Trailer.CHECKSUM, systemStatusFields, YpsoStatus::decodeSystemStatus),
        Decoder("system status stopped", "030310000002000000006400000000000000", Trailer.CHECKSUM, systemStatusFields, YpsoStatus::decodeSystemStatus),
        Decoder("system status temporary basal", "0a09100000024e0000008200000090000000", Trailer.CHECKSUM, systemStatusFields, YpsoStatus::decodeSystemStatus),
        Decoder(
            "bolus status combination", "000000000000000000000000000387b9000032000000640000003200000032000000010000000f000000",
            Trailer.CHECKSUM, bolusStatusFields, YpsoStatus::decodeBolusStatus
        ),
        Decoder(
            "bolus notification", "000000000004ecbb00005e", Trailer.CHECKSUM,
            listOf(Field("fast status", 0, 1), Field("fast sequence", 1, 4), Field("slow status", 5, 1), Field("slow sequence", 6, 4), Field("byte 10", 10, 1)),
            YpsoStatus::decodeBolusNotification
        ),
        Decoder("pump date", "ea070910", Trailer.NONE, listOf(Field("year", 0, 2), Field("month", 2, 1), Field("day", 3, 1)), YpsoClock::decodeDate),
        Decoder("pump time", "17351c", Trailer.NONE, listOf(Field("hour", 0, 1), Field("minute", 1, 1), Field("second", 2, 1)), YpsoClock::decodeTime),
        Decoder("hourly rate", "2d000000", Trailer.COMPLEMENT, listOf(Field("rate", 0, 4)), YpsoSettings::decodeHourlyRate),
        Decoder("active program", "03000000", Trailer.COMPLEMENT, listOf(Field("program", 0, 4)), YpsoSettings::decodeActiveProgram)
    ) + listOf(
        2 to Triple(150, 0, 0), 3 to Triple(50, 15, 0), 18 to Triple(100, 40, 15), 9 to Triple(150, 15, 0), 10 to Triple(150, 1, 0),
        12 to Triple(28, 10, 26), 13 to Triple(19, 23, 0), 14 to Triple(3, 0, 0), 6 to Triple(10, 0, 0), 101 to Triple(65535, 0, 0)
    ).map { (type, values) ->
        Decoder("history type $type", historyBase(type, values.first, values.second, values.third), Trailer.CHECKSUM, historyFields) { body ->
            YpsoHistory.decodeRow(body).then { YpsoHistory.classify(it) }
        }
    }

    private fun withField(base: ByteArray, field: Field, value: Long): ByteArray =
        base.copyOf().also { body -> repeat(field.width) { i -> body[field.offset + i] = (value ushr (8 * i)).toByte() } }

    private fun seal(data: ByteArray, trailer: Trailer): ByteArray = when (trailer) {
        Trailer.CHECKSUM   -> YpsoChecksum.append(data)
        Trailer.COMPLEMENT -> data + u32le(data.u32le(0).inv() and U32_MAX)
        Trailer.NONE       -> data
    }

    @Test
    fun `every decoder fails or stays within its bounds at the extremes of every field`() {
        var decodedAtExtremes = 0
        for (decoder in decoders) {
            val base = hex(decoder.base)
            assertWithMessage("${decoder.name} base").that(decoder.decode(seal(base, decoder.trailer))).isInstanceOf(YpsoDecoding.Ok::class.java)
            for (field in decoder.fields) {
                val max = (1L shl (8 * field.width)) - 1
                for (value in listOf(0L, max - 1, max)) {
                    val result = decoder.decode(seal(withField(base, field, value), decoder.trailer))
                    if (result is YpsoDecoding.Ok) {
                        decodedAtExtremes++
                        val violations = violations(result.value)
                        assertWithMessage("${decoder.name}, ${field.name} = $value decoded to ${result.value}").that(violations).isEmpty()
                    }
                }
            }
        }
        assertWithMessage("decodes that reached the bound check").that(decodedAtExtremes).isGreaterThan(0)
    }

    private fun violations(value: Any?): List<String> = buildList {
        fun check(name: String, actual: Long, max: Long) {
            if (actual !in 0..max) add("$name $actual outside 0..$max")
        }
        when (value) {
            is SystemStatus      -> {
                (value.reservoir as? Reservoir.Level)?.let { check("reservoir", it.centiUnits, YpsoLimits.RESERVOIR_MAX_CENTI_UNITS) }
                check("basal", value.basalCentiUnitsPerHour, YpsoLimits.STATUS_BASAL_MAX_CENTI_UNITS_PER_HOUR)
                check("percent", value.tempBasalPercent, YpsoLimits.TEMP_BASAL_MAX_PERCENT.toLong())
                check("remaining", value.tempBasalMinutesRemaining, YpsoLimits.TEMP_BASAL_MAX_MINUTES.toLong())
                check("battery", value.batteryBars.toLong(), 5)
                if (value.mode == PumpMode.STOPPED && value.basalCentiUnitsPerHour != 0L) add("basal in Stop")
            }

            is BolusStatus       -> {
                val max = YpsoLimits.BOLUS_STATUS_MAX_CENTI_UNITS
                listOf(
                    "fast" to (value.fast.injectedCentiUnits to value.fast.totalCentiUnits),
                    "slow" to (value.slow.injectedCentiUnits to value.slow.totalCentiUnits),
                    "immediate" to (value.slow.immediateInjectedCentiUnits to value.slow.immediateTotalCentiUnits)
                ).forEach { (name, amounts) ->
                    check("$name total", amounts.second, max)
                    check("$name injected", amounts.first, amounts.second)
                }
                check("programmed", value.slow.minutesProgrammed, YpsoLimits.BOLUS_STATUS_MAX_MINUTES)
                check("elapsed", value.slow.minutesElapsed, value.slow.minutesProgrammed)
            }

            is BolusNotification -> Unit
            is LocalDate         -> if (value.year !in YpsoLimits.PUMP_YEARS) add("year ${value.year}")
            is java.time.LocalTime -> Unit
            is BasalProgram      -> Unit
            is Long              -> check("hourly rate", value, YpsoLimits.HOURLY_RATE_MAX_CENTI_UNITS_PER_HOUR)
            is HistoryEvent      -> historyViolations(value).forEach(::add)
            else                 -> add("no bound check for ${value?.let { it::class.simpleName }}")
        }
    }

    private fun historyViolations(event: HistoryEvent): List<String> {
        val amount = YpsoLimits.HISTORY_MAX_CENTI_UNITS
        val minutes = YpsoLimits.HISTORY_MAX_MINUTES
        val percent = YpsoLimits.HISTORY_MAX_PERCENT
        fun within(name: String, actual: Int, max: Int) = if (actual !in 0..max) listOf("$name $actual outside 0..$max") else emptyList()
        return when (event) {
            is HistoryEvent.StandardBolusDone    -> within("delivered", event.deliveredCentiUnits, amount)
            is HistoryEvent.ExtendedBolusDone    -> within("delivered", event.deliveredCentiUnits, amount) + within("minutes", event.elapsedMinutes, minutes)
            is HistoryEvent.CombinationBolusDone -> within("delivered", event.deliveredCentiUnits, amount) +
                within("immediate", event.immediateCentiUnits, event.deliveredCentiUnits) + within("minutes", event.minutes, minutes)

            is HistoryEvent.TempBasalStarted     -> within("percent", event.percent, percent) + within("minutes", event.requestedMinutes, minutes)
            is HistoryEvent.TempBasalEnded       -> within("percent", event.percent, percent) + within("minutes", event.elapsedMinutes, minutes)
            is HistoryEvent.DateSet              -> if (event.date.year !in YpsoLimits.PUMP_YEARS) listOf("year ${event.date.year}") else emptyList()
            is HistoryEvent.CannulaPrimingFinished -> within("primed", event.centiUnits, amount)
            is HistoryEvent.TimeSet, is HistoryEvent.BolusRunning, HistoryEvent.PumpStopped, HistoryEvent.PumpRunning,
            HistoryEvent.PrimingFinished, HistoryEvent.RewindFinished, is HistoryEvent.Alarm, is HistoryEvent.ProgramChanged,
            is HistoryEvent.DailyTotalInsulin, HistoryEvent.BatteryRemoved, is HistoryEvent.DeliveryStatusChanged -> emptyList()
        }
    }
}
