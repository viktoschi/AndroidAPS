package app.aaps.pump.ypsopump.bench

/**
 * Lines in the order they happened, except that a failed restore or a changed active program always comes first.
 * [sync] makes what the sink holds survive the process; it runs after every line that records pump state.
 */
class BenchReport(private val sink: (String) -> Unit = {}, private val sync: () -> Unit = {}) {

    private val first = mutableListOf<String>()
    private val lines = mutableListOf<String>()

    fun line(text: String) {
        lines += text
        sink(text)
    }

    /** Written and synced before a write that changes the pump, so that a run killed after it still says what to restore. */
    fun pending(text: String) {
        line("PUMP CHANGE PENDING: $text")
        sync()
    }

    fun synced(text: String) {
        line(text)
        sync()
    }

    fun restored(text: String) {
        line("RESTORED: $text")
        sync()
    }

    fun restoreFailed(text: String) = firstLine("RESTORE FAILED: $text")

    fun alert(text: String) = firstLine(text)

    private fun firstLine(text: String) {
        first += text
        sink(text)
        sync()
    }

    val restoreFailed: Boolean get() = first.any { it.startsWith("RESTORE FAILED") }

    fun render(): String = (first + lines).joinToString("\n")
}

open class ProbeRefusal(message: String) : Exception(message)

/** A write was due on a link that is not ready; it was not handed to the transport. */
class LinkDown(label: String, state: Any) : ProbeRefusal("$label not sent: link down ($state)")

internal fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }
