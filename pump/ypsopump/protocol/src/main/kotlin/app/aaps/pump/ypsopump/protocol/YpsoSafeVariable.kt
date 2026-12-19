package app.aaps.pump.ypsopump.protocol

/** The pump's GLB, or "safe variable": a value and its complement, both u32 little-endian. */
object YpsoSafeVariable {

    const val SIZE = 8

    fun encode(value: Long): YpsoEncoding<ByteArray> =
        if (value !in 0..U32_MAX) YpsoEncoding.Refused("$value does not fit in u32")
        else YpsoEncoding.Ok(u32le(value) + u32le(value.inv() and U32_MAX))

    fun decode(body: ByteArray): YpsoDecoding<Long> {
        if (body.size != SIZE) return YpsoDecoding.Malformed("length ${body.size}, expected $SIZE")
        val value = body.u32le(0)
        return if (body.u32le(4) == value.inv() and U32_MAX) YpsoDecoding.Ok(value)
        else YpsoDecoding.Malformed("complement does not match")
    }
}
