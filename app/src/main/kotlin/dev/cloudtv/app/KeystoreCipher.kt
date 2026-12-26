package dev.cloudtv.app

import android.annotation.SuppressLint
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dev.cloudtv.core.DropboxCallbackResult
import dev.cloudtv.core.DropboxCredential
import dev.cloudtv.core.DropboxCredentialStore
import dev.cloudtv.core.DropboxPkce
import dev.cloudtv.core.PendingDropboxAuth
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONException
import org.json.JSONObject

/**
 * Encrypts small secrets with a non-exportable AES-256-GCM key in the Android Keystore.
 *
 * When a key is invalidated or ciphertext is corrupted, decryption returns null so the caller
 * clears stale state and prompts the user to reconnect.
 */
class KeystoreCipher(private val alias: String = DEFAULT_ALIAS) {
    fun encrypt(plaintext: String): String? = try {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(iv.size + ciphertext.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(ciphertext, 0, combined, iv.size, ciphertext.size)
        Base64.getEncoder().encodeToString(combined)
    } catch (_: GeneralSecurityException) {
        null
    }

    fun decrypt(encoded: String): String? = try {
        val combined = Base64.getDecoder().decode(encoded)
        if (combined.size <= IV_LENGTH) return null
        val iv = combined.copyOfRange(0, IV_LENGTH)
        val ciphertext = combined.copyOfRange(IV_LENGTH, combined.size)
        val key = existingKey() ?: return null
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        cipher.doFinal(ciphertext).toString(Charsets.UTF_8)
    } catch (_: GeneralSecurityException) {
        deleteKey()
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun existingKey(): SecretKey? {
        val store = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        return store.getKey(alias, null) as? SecretKey
    }

    private fun getOrCreateKey(): SecretKey {
        existingKey()?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(KEY_BITS)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    private fun deleteKey() {
        try {
            val store = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            if (store.containsAlias(alias)) store.deleteEntry(alias)
        } catch (_: Exception) {
            // Already missing or unavailable.
        }
    }

    companion object {
        const val DEFAULT_ALIAS = "couchlight_dropbox_v1"
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_LENGTH = 12
        private const val TAG_BITS = 128
        private const val KEY_BITS = 256
    }
}

/** Stores only the encrypted Dropbox refresh credential in private non-backed-up preferences. */
class EncryptedDropboxCredentialStore(
    context: Context,
    private val cipher: KeystoreCipher = KeystoreCipher(),
) : DropboxCredentialStore {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun load(): DropboxCredential? {
        val encoded = prefs.getString(KEY_CREDENTIAL, null) ?: return null
        val json = cipher.decrypt(encoded) ?: run {
            clear()
            return null
        }
        return try {
            val obj = JSONObject(json)
            val accountId = obj.optString("accountId").takeIf { it.isNotBlank() } ?: return null
            val refreshToken = obj.optString("refreshToken").takeIf { it.isNotBlank() } ?: return null
            val scopes = obj.optString("scopes")
            DropboxCredential(accountId, refreshToken, scopes)
        } catch (_: JSONException) {
            clear()
            null
        }
    }

    @SuppressLint("ApplySharedPref")
    override fun save(credential: DropboxCredential) {
        val json = JSONObject()
            .put("accountId", credential.accountId)
            .put("refreshToken", credential.refreshToken)
            .put("scopes", credential.scopes)
            .toString()
        val encoded = cipher.encrypt(json) ?: return
        // Synchronous commit ensures credential updates survive immediate process death.
        prefs.edit().putString(KEY_CREDENTIAL, encoded).commit()
    }

    @SuppressLint("ApplySharedPref")
    override fun clear() {
        prefs.edit().remove(KEY_CREDENTIAL).commit()
    }

    private companion object {
        const val PREFS_NAME = "dropbox_credentials"
        const val KEY_CREDENTIAL = "credential"
    }
}

/** Persists one encrypted in-flight PKCE transaction across process recreation. */
class PendingDropboxAuthStore(
    context: Context,
    private val cipher: KeystoreCipher = KeystoreCipher(),
) {
    data class Record(val auth: PendingDropboxAuth, val repairingSourceId: String?)

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @SuppressLint("ApplySharedPref")
    @Synchronized
    fun save(record: Record) {
        val json = JSONObject()
            .put("state", record.auth.state)
            .put("codeVerifier", record.auth.codeVerifier)
            .put("redirectUri", record.auth.redirectUri)
            .put("createdAtMs", record.auth.createdAtMs)
            .putOpt("repairing", record.repairingSourceId)
            .toString()
        val encoded = cipher.encrypt(json) ?: return
        // Synchronous commit ensures the pending PKCE transaction is durable before opening the browser.
        prefs.edit().putString(KEY_PENDING, encoded).commit()
    }

    /**
     * Atomically evaluates a pending transaction against an incoming callback.
     *
     * Expired transactions are cleared and ignored. Mismatched or unrelated callbacks leave a
     * legitimate pending transaction intact. Matched outcomes are deleted synchronously so they
     * can be consumed at most once.
     */
    @SuppressLint("ApplySharedPref")
    @Synchronized
    fun consumeIfMatched(
        nowMs: Long,
        evaluate: (PendingDropboxAuth) -> DropboxCallbackResult,
    ): Pair<Record, DropboxCallbackResult>? {
        val encoded = prefs.getString(KEY_PENDING, null) ?: return null
        val record = decode(encoded) ?: run {
            prefs.edit().remove(KEY_PENDING).commit()
            return null
        }
        if (nowMs < record.auth.createdAtMs || nowMs - record.auth.createdAtMs > DropboxPkce.DEFAULT_TTL_MS) {
            prefs.edit().remove(KEY_PENDING).commit()
            return null
        }
        val result = evaluate(record.auth)
        if (result == DropboxCallbackResult.Ignored) return null
        prefs.edit().remove(KEY_PENDING).commit()
        return record to result
    }

    @Synchronized
    fun hasPending(): Boolean = prefs.contains(KEY_PENDING)

    @SuppressLint("ApplySharedPref")
    @Synchronized
    fun clear() {
        prefs.edit().remove(KEY_PENDING).commit()
    }

    private fun decode(encoded: String): Record? {
        val json = cipher.decrypt(encoded) ?: return null
        return try {
            val obj = JSONObject(json)
            val state = obj.optString("state").takeIf { it.isNotBlank() } ?: return null
            val verifier = obj.optString("codeVerifier").takeIf { it.isNotBlank() } ?: return null
            val redirectUri = obj.optString("redirectUri").takeIf { it.isNotBlank() } ?: return null
            val createdAtMs = obj.optLong("createdAtMs", -1L).takeIf { it >= 0L } ?: return null
            val repairing = obj.optString("repairing").takeIf { it.isNotBlank() }
            Record(PendingDropboxAuth(state, verifier, redirectUri, createdAtMs), repairing)
        } catch (_: JSONException) {
            null
        }
    }

    private companion object {
        const val PREFS_NAME = "dropbox_auth_pending"
        const val KEY_PENDING = "pending"
    }
}
