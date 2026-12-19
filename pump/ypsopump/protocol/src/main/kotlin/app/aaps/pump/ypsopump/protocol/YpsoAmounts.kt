package app.aaps.pump.ypsopump.protocol

import kotlin.math.ceil

object YpsoAmounts {

    private const val TIE_TOLERANCE_STEPS = 1e-9

    /**
     * Rounds once to the nearest bolus step. A float error away from a step lands on that step; a value within
     * [TIE_TOLERANCE_STEPS] of a step from an exact tie counts as the tie, and a tie goes to the lower step.
     */
    fun bolusCentiUnits(units: Double): YpsoEncoding<Int> {
        if (!units.isFinite() || units < 0.0) return YpsoEncoding.Refused("$units U is not a deliverable amount")
        val steps = ceil(units * 100.0 / YpsoLimits.BOLUS_STEP_CENTI_UNITS - 0.5 - TIE_TOLERANCE_STEPS)
        val centiUnits = steps * YpsoLimits.BOLUS_STEP_CENTI_UNITS
        if (centiUnits > Int.MAX_VALUE) return YpsoEncoding.Refused("$units U does not fit the wire")
        return YpsoEncoding.Ok(centiUnits.toInt())
    }
}
