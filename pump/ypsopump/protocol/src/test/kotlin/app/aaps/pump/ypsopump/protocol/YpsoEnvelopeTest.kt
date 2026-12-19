package app.aaps.pump.ypsopump.protocol

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class YpsoEnvelopeTest {

    @Test
    fun `counter tail decodes little endian from an independently sealed envelope`() {
        // Synthetic body aabbcc, reboot 8, counter 2743, sealed with libsodium outside this code.
        val opened = YpsoEnvelope.open(
            PUBLIC_TEST_KEY,
            hex("873858d502cde7d78f6906561187572ee28bc6380dd1d0e092b58d09876aea28292a2b2c2d2e2f303132333435363738393a3b3c3d3e3f")
        ).ok()
        assertThat(opened.body.toHex()).isEqualTo("aabbcc")
        assertThat(opened.tail).isEqualTo(CounterTail(8, 2743))
    }

    @Test
    fun `counter tail encodes little endian`() {
        assertThat(CounterTail.encode(CounterTail(8, 2743)).ok().toHex()).isEqualTo("08000000b70a000000000000")
        assertThat(CounterTail.encode(CounterTail(21, 4096)).ok().toHex()).isEqualTo("150000000010000000000000")
        assertThat(CounterTail.encode(CounterTail(-1, 0))).isInstanceOf(YpsoEncoding.Refused::class.java)
        assertThat(CounterTail.encode(CounterTail(0x1_0000_0000L, 0))).isInstanceOf(YpsoEncoding.Refused::class.java)
        assertThat(CounterTail.encode(CounterTail(0, -1))).isInstanceOf(YpsoEncoding.Refused::class.java)
        assertThat(CounterTail.decode(hex("08000000ffffffffffffffff"))).isInstanceOf(YpsoDecoding.NotUnderstood::class.java)
    }

    @Test
    fun `seal lays out ciphertext, tag and nonce and opens again`() {
        val body = YpsoCommands.standardBolus(100).ok()
        val sealed = YpsoEnvelope.seal(PUBLIC_TEST_KEY, body, CounterTail(21, 4096)).ok()
        assertThat(sealed.size).isEqualTo(body.size + 12 + 16 + 24)
        val opened = YpsoEnvelope.open(PUBLIC_TEST_KEY, sealed).ok()
        assertThat(opened.body).isEqualTo(body)
        assertThat(opened.tail).isEqualTo(CounterTail(21, 4096))
        val again = YpsoEnvelope.seal(PUBLIC_TEST_KEY, body, CounterTail(21, 4096)).ok()
        assertThat(again.copyOfRange(again.size - 24, again.size)).isNotEqualTo(sealed.copyOfRange(sealed.size - 24, sealed.size))
    }

    @Test
    fun `a tampered envelope, another key or a short envelope does not open`() {
        val sealed = YpsoEnvelope.seal(PUBLIC_TEST_KEY, hex("010203"), CounterTail(1, 1)).ok()
        listOf(0, 3 + 12, 3 + 12 + 16).forEach { position ->
            val tampered = sealed.copyOf().also { it[position] = (it[position].toInt() xor 1).toByte() }
            assertThat(YpsoEnvelope.open(PUBLIC_TEST_KEY, tampered)).isEqualTo(YpsoDecoding.NotAuthentic)
        }
        assertThat(YpsoEnvelope.open(ByteArray(32), sealed)).isEqualTo(YpsoDecoding.NotAuthentic)
        assertThat(YpsoEnvelope.open(PUBLIC_TEST_KEY, ByteArray(51))).isInstanceOf(YpsoDecoding.Malformed::class.java)
        assertThat(YpsoEnvelope.open(ByteArray(31), sealed)).isInstanceOf(YpsoDecoding.Malformed::class.java)
        assertThat(YpsoEnvelope.seal(ByteArray(16), hex("01"), CounterTail(1, 1))).isInstanceOf(YpsoEncoding.Refused::class.java)
    }
}
