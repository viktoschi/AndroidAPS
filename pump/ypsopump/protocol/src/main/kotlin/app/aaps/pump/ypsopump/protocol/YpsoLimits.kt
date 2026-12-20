package app.aaps.pump.ypsopump.protocol

object YpsoLimits {

    // Commands. Every value here is what an encoder accepts; the pump may accept more.

    const val BOLUS_STEP_CENTI_UNITS = 10

    // Chosen, not observed: the vendor app's input limit. Whether the pump enforces a maximum of its own, and what it
    // returns beyond it, is unknown.
    const val STANDARD_BOLUS_MAX_CENTI_UNITS = 3000

    // Chosen, not observed: the vendor app's input limit, as for a standard bolus.
    const val EXTENDED_BOLUS_MAX_CENTI_UNITS = 3000

    const val EXTENDED_BOLUS_MIN_MINUTES = 15
    const val EXTENDED_BOLUS_MAX_MINUTES = 720
    const val EXTENDED_BOLUS_MINUTE_STEP = 15

    const val TEMP_BASAL_MAX_PERCENT = 500
    const val TEMP_BASAL_MIN_MINUTES = 15
    const val TEMP_BASAL_MAX_MINUTES = 1440

    const val EVENT_RING_SIZE = 3000
    const val ALARM_RING_SIZE = 200
    const val SYSTEM_RING_SIZE = 600

    // Decoders. A value outside these bounds decodes as not understood. Each is a chosen plausibility bound, not the
    // pump's, and held through months of daily use unless its comment says otherwise.

    // A cartridge filled to the maximum reads about 175 U, depending on fill and calibration after the rewind.
    const val RESERVOIR_MAX_CENTI_UNITS = 20000L

    const val STATUS_BASAL_MAX_CENTI_UNITS_PER_HOUR = 4000L

    const val BOLUS_STATUS_MAX_CENTI_UNITS = 3000L

    const val BOLUS_STATUS_MAX_MINUTES = 1440L

    const val HOURLY_RATE_MAX_CENTI_UNITS_PER_HOUR = 4000L

    val PUMP_YEARS = 2000..2099

    // The bolus status bound applied to history amounts; not applied to history rows in daily use.
    const val HISTORY_MAX_CENTI_UNITS = 3000

    // The bolus status bound applied to history minutes; not applied to history rows in daily use.
    const val HISTORY_MAX_MINUTES = 1440

    const val HISTORY_MAX_PERCENT = TEMP_BASAL_MAX_PERCENT
}
