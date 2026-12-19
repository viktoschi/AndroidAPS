package app.aaps.pump.ypsopump.protocol

/** Final-frame write statuses seen on a pump. What each calls for is the driver's decision. */
enum class YpsoWriteStatus(val code: Int) {

    /**
     * A temporary basal out of range, or a standard bolus with its total also in the combination field. Neither had an
     * effect.
     */
    VALUE_INVALID(130),

    /** A temporary basal start while one ran; the new one did not start. */
    TEMP_BASAL_RUNNING(134),

    /** A temporary basal start while the pump was in Stop; it did not start. */
    PUMP_STOPPED(135),

    /** The write counter was not above the last one the pump accepted. The write was not carried out. */
    COUNTER_BELOW_FLOOR(139);

    companion object {

        fun of(code: Int): YpsoWriteStatus? = entries.firstOrNull { it.code == code }
    }
}

/** Read callback statuses seen on a pump. */
enum class YpsoReadStatus(val code: Int) {

    /** On a setting value read. */
    INVALID_ID(131),

    KEY_NOT_ACCEPTED(140);

    companion object {

        fun of(code: Int): YpsoReadStatus? = entries.firstOrNull { it.code == code }
    }
}
