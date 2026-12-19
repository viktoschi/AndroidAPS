package app.aaps.pump.ypsopump.bench

/** A last guard for messages the probe does not write itself, such as Android's own. */
class Redaction(secrets: List<String>) {

    private val secrets = secrets.map { it.trim() }.filter { it.isNotEmpty() }

    fun clean(text: String): String = secrets.fold(text) { acc, secret -> acc.replace(secret, "<redacted>", ignoreCase = true) }
}
