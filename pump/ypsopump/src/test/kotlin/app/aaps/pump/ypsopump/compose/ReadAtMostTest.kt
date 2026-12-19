package app.aaps.pump.ypsopump.compose

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.io.InputStream

class ReadAtMostTest {

    /** An endless stream that counts what was taken from it. */
    private class Endless : InputStream() {

        var taken = 0L

        override fun read(): Int {
            if (taken >= 10L * LIMIT) return -1
            taken++
            return 'a'.code
        }
    }

    @Test
    fun `a file longer than the limit is read only up to the limit`() {
        val stream = Endless()

        val bytes = stream.readAtMost(LIMIT)

        assertThat(bytes.size).isEqualTo(LIMIT)
        assertThat(stream.taken).isEqualTo(LIMIT.toLong())
    }

    @Test
    fun `a shorter file is read whole`() {
        assertThat("key".byteInputStream().readAtMost(LIMIT)).isEqualTo("key".toByteArray())
    }

    private companion object {

        const val LIMIT = 1024
    }
}
