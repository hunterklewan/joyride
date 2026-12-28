package inc.`fun`.joyride

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Stores the user's Gemini API key encrypted with an Android Keystore key. */
internal class GeminiSettings(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("gemini_joyride", Context.MODE_PRIVATE)

    var apiKey: String
        get() = decrypt(prefs.getString(KEY_CIPHER, null).orEmpty())
        set(value) {
            val cleaned = value.trim()
            prefs.edit().apply {
                if (cleaned.isEmpty()) remove(KEY_CIPHER) else putString(KEY_CIPHER, encrypt(cleaned))
            }.apply()
        }

    var model: String
        get() {
            val stored = prefs.getString(KEY_MODEL, null)?.trim().orEmpty()
            if (stored.isEmpty() || stored == "gemini-4-flash-lite" || stored == "gemini-4-lite") {
                prefs.edit().putString(KEY_MODEL, DEFAULT_MODEL).apply()
                return DEFAULT_MODEL
            }
            return stored
        }
        set(value) {
            val cleaned = value.trim().ifEmpty { DEFAULT_MODEL }
            prefs.edit().putString(KEY_MODEL, cleaned).apply()
        }

    val isConfigured: Boolean
        get() = apiKey.isNotBlank()

    private fun encrypt(value: String): String? = runCatching {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val iv = cipher.iv
        val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        val packed = ByteArray(iv.size + encrypted.size)
        System.arraycopy(iv, 0, packed, 0, iv.size)
        System.arraycopy(encrypted, 0, packed, iv.size, encrypted.size)
        Base64.encodeToString(packed, Base64.NO_WRAP)
    }.getOrNull()

    private fun decrypt(packed: String?): String {
        if (packed.isNullOrBlank()) return ""
        return runCatching {
            val bytes = Base64.decode(packed, Base64.NO_WRAP)
            if (bytes.size <= IV_SIZE) return ""
            val cipher = Cipher.getInstance(TRANSFORMATION)
            val iv = bytes.copyOfRange(0, IV_SIZE)
            val encrypted = bytes.copyOfRange(IV_SIZE, bytes.size)
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(encrypted), Charsets.UTF_8)
        }.getOrDefault("")
    }

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build(),
        )
        return generator.generateKey()
    }

    companion object {
        const val DEFAULT_MODEL = "gemini-4-live"
        private const val KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "joyride.gemini.key"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_SIZE = 12
        private const val KEY_CIPHER = "api_key_cipher"
        private const val KEY_MODEL = "model"
    }
}
