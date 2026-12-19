package app.aaps.pump.ypsopump.protocol

enum class BasalProgram(val wire: Long) {

    A(3),
    B(10)
}

object YpsoSettings {

    const val ACTIVE_PROGRAM = 1
    val HOURLY_RATES = 14..61

    fun hourlyRateId(program: BasalProgram, hour: Int): YpsoEncoding<Int> =
        if (hour !in 0..23) YpsoEncoding.Refused("hour $hour outside 0..23")
        else YpsoEncoding.Ok(hour + if (program == BasalProgram.A) 14 else 38)

    fun decodeValue(body: ByteArray): YpsoDecoding<Long> = YpsoSafeVariable.decode(body)

    fun decodeActiveProgram(body: ByteArray): YpsoDecoding<BasalProgram> = decodeValue(body).then { value ->
        BasalProgram.entries.firstOrNull { it.wire == value }?.let { YpsoDecoding.Ok(it) }
            ?: YpsoDecoding.NotUnderstood("active program $value")
    }

    /** Centi-units per hour. */
    fun decodeHourlyRate(body: ByteArray): YpsoDecoding<Long> = decodeValue(body).then { rate ->
        if (rate > YpsoLimits.HOURLY_RATE_MAX_CENTI_UNITS_PER_HOUR) YpsoDecoding.NotUnderstood("hourly rate $rate cU/h") else YpsoDecoding.Ok(rate)
    }

    /** Reading the selector back returns the selected id. */
    fun decodeSelectedId(body: ByteArray): YpsoDecoding<Long> = decodeValue(body)
}
