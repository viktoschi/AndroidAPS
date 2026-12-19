package app.aaps.pump.ypsopump.protocol

sealed interface YpsoEncoding<out T> {

    data class Ok<T>(val value: T) : YpsoEncoding<T>
    data class Refused(val reason: String) : YpsoEncoding<Nothing>
}

sealed interface YpsoDecoding<out T> {

    data class Ok<T>(val value: T) : YpsoDecoding<T>

    sealed interface Failure : YpsoDecoding<Nothing> {

        val reason: String
    }

    /** The bytes break a rule of a known layout: length, checksum, complement, frame header. */
    data class Malformed(override val reason: String) : Failure

    /** The bytes are well formed but carry a value never seen on a pump. */
    data class NotUnderstood(override val reason: String) : Failure

    /** The envelope did not authenticate under the key. */
    data object NotAuthentic : Failure {

        override val reason = "envelope does not authenticate under this key"
    }
}

internal inline fun <T, R> YpsoDecoding<T>.then(next: (T) -> YpsoDecoding<R>): YpsoDecoding<R> = when (this) {
    is YpsoDecoding.Ok      -> next(value)
    is YpsoDecoding.Failure -> this
}

internal inline fun <T, R> YpsoEncoding<T>.then(next: (T) -> YpsoEncoding<R>): YpsoEncoding<R> = when (this) {
    is YpsoEncoding.Ok      -> next(value)
    is YpsoEncoding.Refused -> this
}
