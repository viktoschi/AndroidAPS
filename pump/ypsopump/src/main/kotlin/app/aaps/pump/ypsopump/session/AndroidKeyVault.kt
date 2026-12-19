package app.aaps.pump.ypsopump.session

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Seals with an AES-GCM key that never leaves the Android Keystore: the IV size, the IV, then the ciphertext and its
 * tag. [keystoreKey] returns the existing key, or with `create` a new one when there is none.
 */
class AndroidKeyVault(private val keystoreKey: (create: Boolean) -> SecretKey? = ::androidKeystoreKey) : KeyVault {

    override fun seal(key: ByteArray): ByteArray? = try {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, keystoreKey(true) ?: return null) }
        if (cipher.iv.size != IV_SIZE) null else byteArrayOf(IV_SIZE.toByte()) + cipher.iv + cipher.doFinal(key)
    } catch (_: GeneralSecurityException) {
        null
    } catch (_: ProviderException) {
        null
    } catch (_: IOException) {
        null
    }

    override fun open(sealed: ByteArray): ByteArray? {
        if (sealed.size <= 1 + IV_SIZE + TAG_BITS / 8 || sealed[0].toInt() != IV_SIZE) return null
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, keystoreKey(false) ?: return null, GCMParameterSpec(TAG_BITS, sealed, 1, IV_SIZE))
            cipher.doFinal(sealed, 1 + IV_SIZE, sealed.size - 1 - IV_SIZE)
        } catch (_: GeneralSecurityException) {
            null
        } catch (_: ProviderException) {
            null
        } catch (_: IOException) {
            null
        }
    }

    private companion object {

        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_SIZE = 12
        const val TAG_BITS = 128
    }
}

private const val ANDROID_KEYSTORE = "AndroidKeyStore"
private const val ALIAS = "ypsopump_session_key"
private const val KEY_BITS = 256

private fun androidKeystoreKey(create: Boolean): SecretKey? {
    val existing = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }.getKey(ALIAS, null) as? SecretKey
    if (existing != null || !create) return existing
    return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).run {
        init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(KEY_BITS)
                .build()
        )
        generateKey()
    }
}
