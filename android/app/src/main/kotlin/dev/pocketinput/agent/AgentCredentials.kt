package dev.pocketinput.agent

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class AgentCredentials(context: Context) {
    private val preferences = context.getSharedPreferences("agent_pairing", Context.MODE_PRIVATE)

    fun read(): ByteArray? = decrypt(preferences.getString(PRIMARY, null))

    fun stagedPeer(): String? = preferences.getString(STAGED_PEER, null)

    fun readStaged(peer: String): ByteArray? {
        if (stagedPeer() != peer) return null
        return decrypt(preferences.getString(STAGED, null), peer)
    }

    fun stage(secret: ByteArray, peer: String): Boolean {
        val encoded = encrypt(secret, peer) ?: return false
        val priorStaged = preferences.getString(STAGED, null)
        val priorPeer = stagedPeer()
        if (runCatching {
                preferences.edit().putString(STAGED, encoded).putString(STAGED_PEER, peer).commit()
            }.getOrDefault(false)
        ) return true
        restoreStage(priorStaged, priorPeer)
        return false
    }

    fun promote(peer: String): Boolean {
        val key = readStaged(peer) ?: return false
        val encoded = try {
            encrypt(key) ?: return false
        } finally {
            key.fill(0)
        }
        val staged = preferences.getString(STAGED, null) ?: return false
        val previous = preferences.getString(PRIMARY, null)
        if (runCatching {
                preferences.edit().putString(PRIMARY, encoded).remove(STAGED).remove(STAGED_PEER).commit()
            }.getOrDefault(false)
        ) return true

        // A failed SharedPreferences commit can still update its in-memory values.
        runCatching {
            preferences.edit().putString(PRIMARY, previous).putString(STAGED, staged)
                .putString(STAGED_PEER, peer).commit()
        }
        return false
    }

    private fun restoreStage(encoded: String?, peer: String?) {
        runCatching { preferences.edit().putString(STAGED, encoded).putString(STAGED_PEER, peer).commit() }
    }

    private fun decrypt(stored: String?, peer: String? = null): ByteArray? = runCatching {
        if (stored == null) return null
        val encrypted = Base64.decode(stored, Base64.NO_WRAP)
        if (encrypted.size != 44) return null
        val key = keyStore().getKey(ALIAS, null) as? SecretKey ?: return null
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, encrypted, 0, 12))
        peer?.let { cipher.updateAAD(it.toByteArray(Charsets.US_ASCII)) }
        cipher.doFinal(encrypted, 12, encrypted.size - 12).takeIf { it.size == 16 }
    }.getOrNull()

    private fun encrypt(secret: ByteArray, peer: String? = null): String? = runCatching {
        require(secret.size == 16)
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
        peer?.let { cipher.updateAAD(it.toByteArray(Charsets.US_ASCII)) }
        Base64.encodeToString(cipher.iv + cipher.doFinal(secret), Base64.NO_WRAP)
    }.getOrNull()

    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private companion object {
        const val ALIAS = "pocketinput-agent-pairing"
        const val PRIMARY = "key"
        const val STAGED = "staged_key"
        const val STAGED_PEER = "staged_peer"
    }
}
