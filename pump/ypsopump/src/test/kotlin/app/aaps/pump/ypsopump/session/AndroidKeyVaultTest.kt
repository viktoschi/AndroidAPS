package app.aaps.pump.ypsopump.session

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/** The vault's format checks, with a software AES key standing in for the Keystore's. */
class AndroidKeyVaultTest {

    private val software: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val vault = AndroidKeyVault { software }
    private val key = ByteArray(32) { it.toByte() }

    @Test
    fun `a sealed key opens to the key`() {
        assertThat(vault.open(vault.seal(key)!!)).isEqualTo(key)
    }

    @Test
    fun `damaged sealed keys cannot be opened, and none of them throws`() {
        val sealed = vault.seal(key)!!
        val damaged = listOf(
            ByteArray(0),
            byteArrayOf(12),
            sealed.copyOf(sealed.size - 1),
            sealed.copyOf(1 + 12 + 16),
            sealed.copyOf().also { it[0] = 0 },
            sealed.copyOf().also { it[0] = 16 },
            sealed.copyOf().also { it[0] = 0x7F },
            sealed.copyOf().also { it[0] = -1 },
            sealed.copyOf().also { it[sealed.size - 1] = (it[sealed.size - 1] + 1).toByte() }
        )
        for (bytes in damaged) assertThat(vault.open(bytes)).isNull()
    }

    @Test
    fun `without a Keystore key nothing is sealed or opened`() {
        val sealed = vault.seal(key)!!
        val none = AndroidKeyVault { null }
        assertThat(none.seal(key)).isNull()
        assertThat(none.open(sealed)).isNull()
    }
}
