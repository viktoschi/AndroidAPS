package app.aaps.pump.ypsopump.protocol

enum class BolusBlock(val wire: Int) {

    FAST(1),
    SLOW(2)
}

/** Plaintext bodies of the encrypted writes; the caller seals them with a counter tail. */
object YpsoCommands {

    val STANDARD_BOLUS_CENTI_UNITS = YpsoLimits.BOLUS_STEP_CENTI_UNITS..YpsoLimits.STANDARD_BOLUS_MAX_CENTI_UNITS
    val EXTENDED_BOLUS_CENTI_UNITS = YpsoLimits.BOLUS_STEP_CENTI_UNITS..YpsoLimits.EXTENDED_BOLUS_MAX_CENTI_UNITS
    val EXTENDED_BOLUS_MINUTES = YpsoLimits.EXTENDED_BOLUS_MIN_MINUTES..YpsoLimits.EXTENDED_BOLUS_MAX_MINUTES
    val TEMP_BASAL_PERCENT = 0..YpsoLimits.TEMP_BASAL_MAX_PERCENT
    val TEMP_BASAL_MINUTES = YpsoLimits.TEMP_BASAL_MIN_MINUTES..YpsoLimits.TEMP_BASAL_MAX_MINUTES

    val READABLE_SETTINGS = setOf(YpsoSettings.ACTIVE_PROGRAM) + YpsoSettings.HOURLY_RATES

    val EVENT_INDEXES = 0 until YpsoLimits.EVENT_RING_SIZE
    val ALARM_INDEXES = 0 until YpsoLimits.ALARM_RING_SIZE
    val SYSTEM_HISTORY_INDEXES = 0 until YpsoLimits.SYSTEM_RING_SIZE

    fun standardBolus(centiUnits: Int): YpsoEncoding<ByteArray> = when {
        centiUnits !in STANDARD_BOLUS_CENTI_UNITS                  -> YpsoEncoding.Refused("standard bolus $centiUnits cU outside $STANDARD_BOLUS_CENTI_UNITS")
        centiUnits % YpsoLimits.BOLUS_STEP_CENTI_UNITS != 0      -> YpsoEncoding.Refused("standard bolus $centiUnits cU is not a whole 0.1 U step")
        else                                                      -> YpsoEncoding.Ok(bolus(centiUnits, 0, BolusBlock.FAST))
    }

    fun extendedBolus(centiUnits: Int, minutes: Int): YpsoEncoding<ByteArray> = when {
        centiUnits !in EXTENDED_BOLUS_CENTI_UNITS                  -> YpsoEncoding.Refused("extended bolus $centiUnits cU outside $EXTENDED_BOLUS_CENTI_UNITS")
        centiUnits % YpsoLimits.BOLUS_STEP_CENTI_UNITS != 0      -> YpsoEncoding.Refused("extended bolus $centiUnits cU is not a whole 0.1 U step")
        minutes !in EXTENDED_BOLUS_MINUTES                         -> YpsoEncoding.Refused("extended bolus over $minutes min outside $EXTENDED_BOLUS_MINUTES")
        minutes % YpsoLimits.EXTENDED_BOLUS_MINUTE_STEP != 0       -> YpsoEncoding.Refused("extended bolus over $minutes min is not a multiple of ${YpsoLimits.EXTENDED_BOLUS_MINUTE_STEP}")
        else                                                      -> YpsoEncoding.Ok(bolus(centiUnits, minutes, BolusBlock.SLOW))
    }

    fun cancelBolus(block: BolusBlock): ByteArray = YpsoChecksum.append(ByteArray(12) + block.wire.toByte())

    fun startTempBasal(percent: Int, minutes: Int): YpsoEncoding<ByteArray> = when {
        percent !in TEMP_BASAL_PERCENT -> YpsoEncoding.Refused("temporary basal $percent % outside $TEMP_BASAL_PERCENT")
        percent == 100                 -> YpsoEncoding.Refused("100 % ends a temporary basal instead of starting one")
        minutes !in TEMP_BASAL_MINUTES -> YpsoEncoding.Refused("temporary basal for $minutes min outside $TEMP_BASAL_MINUTES")
        else                           -> YpsoEncoding.Ok(tempBasal(percent, minutes))
    }

    /** Any percent for 0 minutes ends a running temporary basal and is harmless when none runs. */
    fun stopTempBasal(): ByteArray = tempBasal(100, 0)

    fun selectSetting(id: Int): YpsoEncoding<ByteArray> =
        if (id !in READABLE_SETTINGS) YpsoEncoding.Refused("setting $id was never read from a pump")
        else YpsoSafeVariable.encode(id.toLong())

    /** Selects a row of the event ring; the ring's value characteristic advances the selector on each read. */
    fun selectEvent(index: Int): YpsoEncoding<ByteArray> =
        if (index !in EVENT_INDEXES) YpsoEncoding.Refused("event index $index outside $EVENT_INDEXES")
        else YpsoSafeVariable.encode(index.toLong())

    /** Selects a row of the alarm ring. Its value characteristic is [YpsoCharacteristic.ALARM_VALUE]. */
    fun selectAlarm(index: Int): YpsoEncoding<ByteArray> =
        if (index !in ALARM_INDEXES) YpsoEncoding.Refused("alarm index $index outside $ALARM_INDEXES")
        else YpsoSafeVariable.encode(index.toLong())

    /** Selects a row of the system history ring. Its value characteristic is [YpsoCharacteristic.SYSTEM_HISTORY_VALUE]. */
    fun selectSystemHistory(index: Int): YpsoEncoding<ByteArray> =
        if (index !in SYSTEM_HISTORY_INDEXES) YpsoEncoding.Refused("system history index $index outside $SYSTEM_HISTORY_INDEXES")
        else YpsoSafeVariable.encode(index.toLong())

    private fun bolus(centiUnits: Int, minutes: Int, block: BolusBlock): ByteArray =
        YpsoChecksum.append(u32le(centiUnits.toLong()) + u32le(minutes.toLong()) + u32le(0) + block.wire.toByte())

    private fun tempBasal(percent: Int, minutes: Int): ByteArray =
        u32le(percent.toLong()) + u32le(percent.toLong().inv() and U32_MAX) + u32le(minutes.toLong()) + u32le(minutes.toLong().inv() and U32_MAX)
}
