package dev.cloudtv.app

import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.DocumentsContract
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Host-driven provider probes over selections the owner already made in the app.
 *
 * Every test is skipped unless the host passes `-e probe <name>`, so ordinary test runs never touch
 * the cloud. Instrumentation starts a fresh process, so a pass also proves the grant survived it.
 */
@RunWith(AndroidJUnit4::class)
class ProviderProbeTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val args: Bundle = InstrumentationRegistry.getArguments()
    private val phoneSources = context.app.sources.sources.value.filter { it.provider == context.app.providers.phone.id }

    private fun grantedTree() = Uri.parse(checkNotNull(phoneSources.firstNotNullOfOrNull { it.folder }) { "no folder selected" })

    @Test
    fun listGrantedTree() {
        assumeTrue(args.getString("probe") == "list")
        val tree = grantedTree()
        val documents = SafDocuments(context.contentResolver)
        val start = SystemClock.elapsedRealtime()
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        val listing = documents.children(tree, rootId)
        val report = JSONObject()
            .put("persisted", context.contentResolver.persistedUriPermissions.any { it.uri == tree })
            .put("listMs", SystemClock.elapsedRealtime() - start)
            .put("loading", listing.loading)
        val items = JSONArray()
        listing.entries.forEachIndexed { index, entry ->
            val item = JSONObject()
                .put("alias", "item-$index")
                .put("folder", entry.isContainer)
                .put("mime", entry.mimeType)
                .put("size", entry.size ?: JSONObject.NULL)
                .put("hasModified", entry.modifiedAt != null)
                .put("nonAsciiTitle", entry.title.any { it.code > 127 })
            if (entry.isContainer) {
                val nested = documents.children(tree, entry.id)
                item.put("children", nested.entries.size).put("childrenLoading", nested.loading)
            }
            items.put(item)
        }
        emit(report.put("items", items))
    }

    @Test
    fun boundedReads() {
        assumeTrue(args.getString("probe") == "read")
        val report = Probe(
            context,
            target(),
            Probe.Options(
                baselineSeconds = args.getString("baseline")?.toInt() ?: 15,
                afterCloseSeconds = args.getString("after")?.toInt() ?: 30,
                tailFirst = args.getString("tailFirst") == "true",
                expected = if (args.getString("target")!!.startsWith("fixture:")) FixtureProvider::byteAt else null,
            ),
        ).run()
        emit(report)
        assertTrue("probe did not finish", !report.has("aborted") && !report.has("error"))
    }

    /** `fixture:ID` is a deterministic document, `tree:N` is the Nth child of the granted folder, `video:N` the Nth picked document. */
    private fun target(): Uri {
        val (kind, index) = checkNotNull(args.getString("target")) { "missing target" }.split(":")
        if (kind == "fixture") {
            return DocumentsContract.buildDocumentUri("${context.packageName}.fixture", index)
        }
        if (kind == "video") return Uri.parse(phoneSources.flatMap { it.videos }[index.toInt()])
        val tree = grantedTree()
        val children = SafDocuments(context.contentResolver)
            .children(tree, DocumentsContract.getTreeDocumentId(tree)).entries
        return DocumentsContract.buildDocumentUriUsingTree(tree, children[index.toInt()].id)
    }

    private fun emit(report: JSONObject) {
        File(context.filesDir, "probe-report.json").writeText(report.toString())
    }
}
