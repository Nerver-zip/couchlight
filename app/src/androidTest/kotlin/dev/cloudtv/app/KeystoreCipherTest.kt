package dev.cloudtv.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.security.KeyStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class KeystoreCipherTest {
    private val testAlias = "couchlight_dropbox_test_v1"
    private val cipher = KeystoreCipher(testAlias)

    @After
    fun cleanUp() {
        runCatching {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (store.containsAlias(testAlias)) store.deleteEntry(testAlias)
        }
    }

    @Test
    fun encryptsAndDecryptsRoundTrip() {
        val secret = """{"accountId":"dbid:test","refreshToken":"rt-synthetic-123"}"""
        val encrypted = cipher.encrypt(secret)
        assertNotNull(encrypted)
        assertNotEquals(secret, encrypted)
        assertEquals(secret, cipher.decrypt(encrypted!!))
    }

    @Test
    fun rejectsTamperedCiphertextAndRecoversFromDeletedKey() {
        val encrypted = cipher.encrypt("refresh-token-synthetic")!!
        val tampered = encrypted.dropLast(2) + if (encrypted.endsWith("AA")) "BB" else "AA"
        assertNull(cipher.decrypt(tampered))

        val reEncrypted = cipher.encrypt("second-token")!!
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        store.deleteEntry(testAlias)
        assertNull("deleted keystore key must return null gracefully", cipher.decrypt(reEncrypted))
    }
}
