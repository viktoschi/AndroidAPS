package app.aaps.pump.ypsopump.bench

import app.aaps.pump.ypsopump.protocol.YpsoEnvelope

/** Every run argument the probe reads; the instrumented entry point passes only these on. */
object BenchArgumentNames {

    const val STEP = "step"
    const val KEY = "key"
    const val ADDRESS = "address"
    const val BENCH = "bench"
    const val START_COUNTER = "startCounter"
}

/** The operator's statement, passed as `-e bench connected-to-no-one`, that the pump is a bench pump connected to no one. */
const val BENCH_STATEMENT = "connected-to-no-one"

sealed class ArgumentSpec(val name: String, val required: Boolean, val description: String) {

    abstract fun check(value: String): String?

    class Number(name: String, val range: LongRange, required: Boolean, description: String, val default: Long? = null, val step: Long = 1) :
        ArgumentSpec(name, required, description) {

        override fun check(value: String): String? {
            val number = value.trim().toLongOrNull() ?: return "-e $name must be a whole number"
            return when {
                number !in range     -> "-e $name $number is outside $range"
                number % step != 0L -> "-e $name $number is not a multiple of $step"
                else                 -> null
            }
        }
    }

    class Choice(name: String, val choices: List<String>, required: Boolean, description: String, val default: String? = null) : ArgumentSpec(name, required, description) {

        override fun check(value: String): String? = if (value.trim() in choices) null else "-e $name must be one of ${choices.joinToString()}"
    }
}

class BenchArguments(private val raw: Map<String, String>) {

    val step: String? get() = raw[BenchArgumentNames.STEP]?.trim()?.takeIf { it.isNotEmpty() }

    val benchStatement: Boolean get() = raw[BenchArgumentNames.BENCH]?.trim() == BENCH_STATEMENT

    fun key(): ByteArray {
        val text = raw[BenchArgumentNames.KEY]?.trim() ?: throw ProbeRefusal("no key: pass -e key with the 64 hex digits of the session key")
        if (!text.matches(Regex("[0-9A-Fa-f]{${YpsoEnvelope.KEY_SIZE * 2}}"))) throw ProbeRefusal("-e key is not ${YpsoEnvelope.KEY_SIZE * 2} hex digits")
        return ByteArray(YpsoEnvelope.KEY_SIZE) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    fun address(): String {
        val text = raw[BenchArgumentNames.ADDRESS]?.trim() ?: throw ProbeRefusal("no address: pass -e address with the pump's Bluetooth address")
        if (!text.matches(Regex("[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}"))) throw ProbeRefusal("-e address is not in AA:BB:CC:DD:EE:FF form")
        return text.uppercase()
    }

    fun startCounter(): Long? = raw[BenchArgumentNames.START_COUNTER]?.let { value ->
        value.trim().toLongOrNull()?.takeIf { it in COUNTER_RANGE } ?: throw ProbeRefusal("-e ${BenchArgumentNames.START_COUNTER} must be a whole number in $COUNTER_RANGE")
    }

    fun check(spec: ArgumentSpec) {
        val value = raw[spec.name]
        if (value == null) {
            if (spec.required) throw ProbeRefusal("missing -e ${spec.name}: ${spec.description}")
            return
        }
        spec.check(value)?.let { throw ProbeRefusal(it) }
    }

    fun number(spec: ArgumentSpec.Number): Long =
        numberOrNull(spec) ?: spec.default ?: throw ProbeRefusal("missing -e ${spec.name}: ${spec.description}")

    /** Checked again where it is used, so a value outside the step's limits never reaches a command. */
    fun numberOrNull(spec: ArgumentSpec.Number): Long? {
        check(spec)
        return raw[spec.name]?.trim()?.toLong()
    }

    fun choice(spec: ArgumentSpec.Choice): String = raw[spec.name]?.trim() ?: spec.default ?: throw ProbeRefusal("missing -e ${spec.name}: ${spec.description}")

    companion object {

        val COUNTER_RANGE = 1L..0xFFFF_FFFFL
    }
}
