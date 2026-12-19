package app.aaps.pump.ypsopump.protocol

import com.google.crypto.tink.subtle.XChaCha20Poly1305
import java.security.GeneralSecurityException

/** The reboot counter u32 then counter u64, both little-endian, as the last 12 plaintext bytes. */
data class CounterTail(val reboot: Long, val counter: Long) {

    companion object {

        const val SIZE = 12

        fun encode(tail: CounterTail): YpsoEncoding<ByteArray> = when {
            tail.reboot !in 0..U32_MAX -> YpsoEncoding.Refused("reboot counter ${tail.reboot} does not fit in u32")
            tail.counter < 0           -> YpsoEncoding.Refused("counter ${tail.counter} is negative")
            else                       -> YpsoEncoding.Ok(u32le(tail.reboot) + u64le(tail.counter))
        }

        fun decode(bytes: ByteArray): YpsoDecoding<CounterTail> {
            if (bytes.size != SIZE) return YpsoDecoding.Malformed("tail of ${bytes.size} bytes")
            val counter = bytes.u64le(4)
            if (counter > Long.MAX_VALUE.toULong()) return YpsoDecoding.NotUnderstood("counter $counter above 2^63")
            return YpsoDecoding.Ok(CounterTail(bytes.u32le(0), counter.toLong()))
        }
    }
}

class OpenedMessage(val body: ByteArray, val tail: CounterTail)

/** XChaCha20-Poly1305 without associated data over body + counter tail; the nonce follows tag. */
object YpsoEnvelope {

    const val KEY_SIZE = 32
    const val TAG_SIZE = 16
    const val NONCE_SIZE = 24
    const val OVERHEAD = CounterTail.SIZE + TAG_SIZE + NONCE_SIZE

    fun seal(key: ByteArray, body: ByteArray, tail: CounterTail): YpsoEncoding<ByteArray> {
        if (key.size != KEY_SIZE) return YpsoEncoding.Refused("key of ${key.size} bytes")
        return CounterTail.encode(tail).then { tailBytes ->
            val nonceFirst = XChaCha20Poly1305(key).encrypt(body + tailBytes, ByteArray(0))
            YpsoEncoding.Ok(nonceFirst.copyOfRange(NONCE_SIZE, nonceFirst.size) + nonceFirst.copyOfRange(0, NONCE_SIZE))
        }
    }

    fun open(key: ByteArray, envelope: ByteArray): YpsoDecoding<OpenedMessage> {
        if (key.size != KEY_SIZE) return YpsoDecoding.Malformed("key of ${key.size} bytes")
        if (envelope.size < OVERHEAD) return YpsoDecoding.Malformed("envelope of ${envelope.size} bytes is shorter than $OVERHEAD")
        val split = envelope.size - NONCE_SIZE
        val plaintext = try {
            XChaCha20Poly1305(key).decrypt(envelope.copyOfRange(split, envelope.size) + envelope.copyOfRange(0, split), ByteArray(0))
        } catch (_: GeneralSecurityException) {
            return YpsoDecoding.NotAuthentic
        }
        val bodySize = plaintext.size - CounterTail.SIZE
        return CounterTail.decode(plaintext.copyOfRange(bodySize, plaintext.size)).then { tail ->
            YpsoDecoding.Ok(OpenedMessage(plaintext.copyOfRange(0, bodySize), tail))
        }
    }
}
