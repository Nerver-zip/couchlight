package dev.cloudtv.app

import android.net.Uri
import android.provider.DocumentsContract
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.cloudtv.core.BlockCache
import dev.cloudtv.core.MediaTransfer
import dev.cloudtv.core.NotSeekableException
import java.io.ByteArrayOutputStream
import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** SAF behaviour on a real device against the deterministic debug provider. */
@RunWith(AndroidJUnit4::class)
class SafSourceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val authority = "${context.packageName}.fixture"
    private val tree: Uri = DocumentsContract.buildTreeDocumentUri(authority, FixtureProvider.ROOT)
    private val folder = SafSource.folder(context.contentResolver, tree, persistent = true)

    private fun expected(first: Long, count: Int) = ByteArray(count) { FixtureProvider.byteAt(first + it) }

    private fun copy(id: String, first: Long, last: Long): ByteArray = folder.open(id).use { reader ->
        ByteArrayOutputStream().also { MediaTransfer(reader, "s", id, BlockCache()).copy(first, last, it) }.toByteArray()
    }

    @Test
    fun listsOneLevelWithOpaqueIds() {
        val root = folder.list(null)
        assertFalse(root.loading)
        val nested = root.entries.single { it.isContainer }
        assertEquals("Séries & Ação", nested.title)
        assertNull("unknown size stays unknown", root.entries.single { it.id == "nosize" }.size)
        val children = folder.list(nested.id)
        assertTrue("incomplete listings are reported", children.loading)
        assertEquals(2, children.entries.map { it.id }.toSet().size)
        assertEquals("duplicate names are kept", 1, children.entries.map { it.title }.toSet().size)
    }

    @Test
    fun readsExactBytesAtEveryDistance() {
        val huge = FixtureProvider.FIXTURES.single { it.id == "huge" }.size
        val block = BlockCache.BLOCK_BYTES.toLong()
        for (first in listOf(0L, block - 10, 1L shl 32, huge - 20)) {
            assertArrayEquals("at $first", expected(first, 20), copy("huge", first, first + 19))
        }
        assertArrayEquals(expected(5, 700_000), copy("plain", 5, 700_004))
    }

    @Test
    fun independentReadersDoNotDisturbEachOther() {
        folder.open("huge").use { reader ->
            val a = reader.openStream(0, 1 shl 20)
            val b = reader.openStream(1L shl 32, 1 shl 20)
            val one = ByteArray(1000)
            val two = ByteArray(1000)
            for (i in 0 until 50) {
                assertEquals(1000, a.read(one, 0, 1000))
                assertEquals(1000, b.read(two, 0, 1000))
                assertArrayEquals(expected(i * 1000L, 1000), one)
                assertArrayEquals(expected((1L shl 32) + i * 1000L, 1000), two)
            }
        }
    }

    @Test
    fun takesTheLengthFromTheDescriptorWhenMetadataHasNone() {
        folder.open("nosize").use { assertEquals(3L shl 20, it.length) }
        folder.open("empty").use {
            assertEquals(0, it.length)
            assertEquals(-1, it.readAt(0, ByteArray(1), 0, 1))
        }
    }

    @Test
    fun refusesPipesAndBrokenDocuments() {
        folder.open("pipe").use { reader ->
            assertThrows(NotSeekableException::class.java) { reader.readAt(5L shl 20, ByteArray(1), 0, 1) }
        }
        assertThrows(IOException::class.java) { folder.open("broken") }
        assertThrows(IOException::class.java) { folder.open("missing") }
    }

    @Test
    fun knowsWhichProviderDownloadsFirst() {
        assertTrue(SafSource.downloadsBeforeOpening(Uri.parse("content://com.google.android.apps.docs.storage/tree/x")))
        assertFalse(SafSource.downloadsBeforeOpening(tree))
        assertTrue(folder.capabilities.randomAccess)
    }
}
