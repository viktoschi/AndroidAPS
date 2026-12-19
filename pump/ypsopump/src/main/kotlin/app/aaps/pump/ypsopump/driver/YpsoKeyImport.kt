package app.aaps.pump.ypsopump.driver

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

sealed interface KeyImport {

    /** [pump] is the identity a session file names; null for a bare key. */
    class Candidate(val key: ByteArray, val pump: YpsoIdentity?) : KeyImport

    data class Invalid(val reason: Reason) : KeyImport

    enum class Reason { NOT_A_KEY, ZERO_KEY, NOT_A_SESSION_FILE, IDENTITY_INCONSISTENT, OTHER_PUMP }
}

/** Reads a key given as 64 hex characters or as the key extractor's session file (schema version 1). */
object YpsoKeyImport {

    private val hex = Regex("""[0-9A-Fa-f]{64}""")
    private const val MAX_FILE_CHARACTERS = 64 * 1024

    fun parse(text: String, paired: YpsoIdentity): KeyImport {
        val trimmed = text.trim()
        val read = if (trimmed.startsWith("{")) sessionFile(trimmed) else bareKey(trimmed)
        if (read !is KeyImport.Candidate) return read
        if (read.pump != null && read.pump != paired) {
            read.key.fill(0)
            return KeyImport.Invalid(KeyImport.Reason.OTHER_PUMP)
        }
        return read
    }

    private fun bareKey(text: String): KeyImport {
        if (!hex.matches(text)) return KeyImport.Invalid(KeyImport.Reason.NOT_A_KEY)
        val key = text.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        if (key.all { it == 0.toByte() }) return KeyImport.Invalid(KeyImport.Reason.ZERO_KEY)
        return KeyImport.Candidate(key, null)
    }

    private fun sessionFile(text: String): KeyImport {
        if (text.length > MAX_FILE_CHARACTERS) return KeyImport.Invalid(KeyImport.Reason.NOT_A_SESSION_FILE)
        val root = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return KeyImport.Invalid(KeyImport.Reason.NOT_A_SESSION_FILE)
        val version = (root["schema_version"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
        val pump = root["pump"] as? JsonObject
        val serial = pump?.string("serial")
        val mac = pump?.string("mac")?.uppercase()
        val key = root.string("shared_key")
        if (version != 1 || serial == null || mac == null || key == null) return KeyImport.Invalid(KeyImport.Reason.NOT_A_SESSION_FILE)
        val identity = YpsoIdentity.of("YpsoPump_$serial", mac) ?: return KeyImport.Invalid(KeyImport.Reason.IDENTITY_INCONSISTENT)
        return when (val bare = bareKey(key)) {
            is KeyImport.Candidate -> KeyImport.Candidate(bare.key, identity)
            is KeyImport.Invalid   -> bare
        }
    }

    private fun JsonObject.string(name: String): String? = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
}
