package dev.cloudtv.app

import android.content.Context
import android.os.Build
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** The few choices a user has, and the identity that TVs recognise this phone by. */
class AppSettings(private val context: Context) {
    private val choices = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val identity = context.getSharedPreferences("identity", Context.MODE_PRIVATE)
    private val idle = MutableStateFlow(choices.getInt(KEY_IDLE, DEFAULT_IDLE_MINUTES))
    private val name = MutableStateFlow(choices.getString(KEY_NAME, null))

    /** Null until the user chooses one, so the default follows the language. */
    val customName: StateFlow<String?> = name

    val defaultName: String get() = "${context.getString(R.string.app_name)} (${Build.MODEL})"

    val tvName: String get() = name.value ?: defaultName

    fun setTvName(value: String) {
        val next = value.trim().take(MAX_NAME).takeIf { it.isNotEmpty() && it != defaultName }
        choices.edit().putString(KEY_NAME, next).apply()
        name.value = next
    }

    /** Minutes without playback before sharing ends, or 0 for never. */
    val idleMinutes: StateFlow<Int> = idle

    fun setIdleMinutes(value: Int) {
        choices.edit().putInt(KEY_IDLE, value).apply()
        idle.value = value
    }

    /** The account that consented, so that later requests do not ask which one to use. */
    fun account(provider: String): String? = identity.getString("account:$provider", null)

    fun setAccount(provider: String, value: String?) = identity.edit().putString("account:$provider", value).apply()

    /** Random, so it says nothing about the phone, and stable, so renderers recognise the server. */
    val deviceUuid: String
        get() = identity.getString(KEY_UUID, null)
            ?: UUID.randomUUID().toString().also { identity.edit().putString(KEY_UUID, it).apply() }

    val objectIdSecret: ByteArray
        get() {
            identity.getString(KEY_SECRET, null)?.let { return Base64.getDecoder().decode(it) }
            val secret = ByteArray(32).also(SecureRandom()::nextBytes)
            identity.edit().putString(KEY_SECRET, Base64.getEncoder().encodeToString(secret)).apply()
            return secret
        }

    companion object {
        const val DEFAULT_IDLE_MINUTES = 60
        const val MAX_NAME = 40
        private const val KEY_IDLE = "idleMinutes"
        private const val KEY_NAME = "tvName"
        private const val KEY_UUID = "uuid"
        private const val KEY_SECRET = "secret"
    }
}
