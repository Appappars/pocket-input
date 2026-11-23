package dev.pocketinput.agent

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class AgentCredentials(context: Context) {
    private val preferences = context.getSharedPreferences("agent_pairing", Context.MODE_PRIVATE)

    fun read(): ByteArray? = runCatching {
        val stored = preferences.getString("key", null) ?: return null
        val encrypted = Base64.decode(stored, Base64.NO_WRAP)
        if (encrypted.size != 44) return null
        val key = keyStore().getKey(ALIAS, null) as? SecretKey ?: return null
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, encrypted, 0, 12))
        cipher.doFinal(encrypted, 12, encrypted.size - 12).takeIf { it.size == 16 }
    }.getOrNull()

    fun create(): String? {
        val secret = ByteArray(16).also(SecureRandom()::nextBytes)
        return try {
            val store = keyStore()
            val existing = store.getKey(ALIAS, null) as? SecretKey
            val key = existing ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
                init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build())
                generateKey()
            }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val encoded = Base64.encodeToString(cipher.iv + cipher.doFinal(secret), Base64.NO_WRAP)
            if (!preferences.edit().putString("key", encoded).commit()) null
            else secret.asSequence().map { (it.toInt() and 255).toString(16).padStart(2, '0') }
                .chunked(2).joinToString(" ") { it.joinToString("") }
        } catch (_: Exception) {
            null
        } finally {
            secret.fill(0)
        }
    }

    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private companion object {
        const val ALIAS = "pocketinput-agent-pairing"
    }
}
