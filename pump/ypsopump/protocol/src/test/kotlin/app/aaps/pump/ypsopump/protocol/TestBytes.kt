package app.aaps.pump.ypsopump.protocol

import com.google.common.truth.Truth.assertWithMessage

internal fun hex(value: String): ByteArray = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

internal fun <T> YpsoDecoding<T>.ok(): T {
    assertWithMessage("decoding result").that(this).isInstanceOf(YpsoDecoding.Ok::class.java)
    return (this as YpsoDecoding.Ok).value
}

internal fun <T> YpsoEncoding<T>.ok(): T {
    assertWithMessage("encoding result").that(this).isInstanceOf(YpsoEncoding.Ok::class.java)
    return (this as YpsoEncoding.Ok).value
}

/** The captured envelopes were re-encrypted under this public key: bytes 00..1f. */
internal val PUBLIC_TEST_KEY = ByteArray(32) { it.toByte() }

internal fun openCapture(vararg frames: String): ByteArray =
    YpsoEnvelope.open(PUBLIC_TEST_KEY, YpsoFraming.reassemble(frames.map(::hex)).ok()).ok().body
