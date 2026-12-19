package app.aaps.pump.ypsopump.emulator

import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.shared.tests.AAPSLoggerTest
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.time.ZoneOffset
import kotlin.random.Random

class YpsoPumpKeyLogTest {

    private class RecordingLogger : AAPSLogger by AAPSLoggerTest() {

        val lines = mutableListOf<String>()

        override fun info(tag: LTag, message: String) {
            if (tag == LTag.PUMPEMULATOR) lines += message
        }
    }

    private val logger = RecordingLogger()

    private fun newPump(seed: Int = 3, aapsLogger: AAPSLogger? = logger) =
        YpsoPumpEmulator(aapsLogger = aapsLogger, clock = { PHONE_START }, zone = ZoneOffset.UTC, random = Random(seed))

    private fun keyLines() = logger.lines.filter { Regex("\\b[0-9a-f]{64}\\b").containsMatchIn(it) }

    private fun assertNames(line: String, pump: YpsoPumpEmulator) {
        assertThat(line).contains(pump.name)
        assertThat(line).contains(pump.address)
        assertThat(line).contains(pump.key.toHex())
    }

    @Test
    fun `a new pump logs one line with its name, address and key`() {
        val pump = newPump()

        assertThat(keyLines()).hasSize(1)
        assertNames(keyLines().single(), pump)
    }

    @Test
    fun `a restored pump logs the key it was saved with`() {
        val saved = newPump(aapsLogger = null).saveState()
        val restored = YpsoPumpEmulator.restore(saved, aapsLogger = logger, clock = { PHONE_START }, zone = ZoneOffset.UTC)

        assertThat(keyLines()).hasSize(1)
        assertNames(keyLines().single(), restored)
    }

    @Test
    fun `a key exchange logs the new key`() {
        val pump = newPump()
        val old = pump.key.toHex()

        val new = pump.exchangeKey(Random(99)).toHex()

        assertThat(new).isNotEqualTo(old)
        assertThat(keyLines()).hasSize(2)
        assertNames(keyLines().last(), pump)
        assertThat(keyLines().last()).doesNotContain(old)
    }

    @Test
    fun `a replaced pump logs the new pump's name, address and key`() {
        val pump = newPump()
        val oldName = pump.name
        val oldAddress = pump.address
        val oldKey = pump.key.toHex()

        pump.replaceWithNewPump(Random(42))

        assertThat(pump.name).isNotEqualTo(oldName)
        assertThat(keyLines()).hasSize(2)
        val line = keyLines().last()
        assertNames(line, pump)
        assertThat(line).doesNotContain(oldName)
        assertThat(line).doesNotContain(oldAddress)
        assertThat(line).doesNotContain(oldKey)
    }

    @Test
    fun `without a logger the pump is created, exchanges its key and is replaced without failing`() {
        val pump = newPump(aapsLogger = null)

        pump.exchangeKey(Random(99))
        pump.replaceWithNewPump(Random(42))

        assertThat(pump.key).hasLength(32)
        assertThat(logger.lines).isEmpty()
    }
}
