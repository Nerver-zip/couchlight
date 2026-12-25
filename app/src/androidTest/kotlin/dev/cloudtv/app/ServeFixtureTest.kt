package dev.cloudtv.app

import android.net.wifi.WifiManager
import android.os.SystemClock
import android.provider.DocumentsContract
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.cloudtv.core.Library
import dev.cloudtv.core.MediaServer
import dev.cloudtv.core.SharedRoot
import java.io.File
import java.util.UUID
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Serves the deterministic fixture on the real network for scripts/check.sh, without touching what
 * the owner selected. Skipped unless the host passes `-e serve SECONDS`.
 */
@RunWith(AndroidJUnit4::class)
class ServeFixtureTest {
    @Test
    fun serveUntilTheHostIsDone() {
        val seconds = InstrumentationRegistry.getArguments().getString("serve")?.toInt()
        assumeTrue(seconds != null)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val tree = DocumentsContract.buildTreeDocumentUri("${context.packageName}.fixture", FixtureProvider.ROOT)
        val (_, lan) = checkNotNull(WifiLan(context).current()) { "no Wi-Fi" }
        val library = Library(listOf(SharedRoot("fixture", "Fixture", SafSource.folder(context.contentResolver, tree, true))), "Fixture", ByteArray(32))
        val server = MediaServer(lan, UUID.randomUUID().toString(), "Fixture", "test", library)
        val lock = context.getSystemService(WifiManager::class.java).createMulticastLock("cloudtv:test").apply { acquire() }
        val done = File(context.filesDir, "serve-done").apply { delete() }
        try {
            server.start()
            val end = SystemClock.elapsedRealtime() + seconds!! * 1000L
            while (SystemClock.elapsedRealtime() < end && !done.exists()) SystemClock.sleep(250)
        } finally {
            server.stop()
            lock.release()
            done.delete()
        }
    }
}
