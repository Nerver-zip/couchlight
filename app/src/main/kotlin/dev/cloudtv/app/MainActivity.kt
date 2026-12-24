package dev.cloudtv.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import dev.cloudtv.core.MediaEntry
import dev.cloudtv.core.VideoTypes
import java.io.IOException
import java.util.concurrent.Executors

/** The only screen: what is shared, with which access, and the controls to start and stop. */
class MainActivity : Activity() {
    private lateinit var access: AccessStore
    private val background = Executors.newSingleThreadExecutor()
    private val onState: (ShareState) -> Unit = { render() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.main)
        access = AccessStore(this)
        onClick(R.id.start, ::start)
        onClick(R.id.stop) { ShareService.stop(this) }
        onClick(R.id.choose_folder, ::chooseFolder)
        onClick(R.id.choose_folder_video) { browseFolder(emptyList()) }
        onClick(R.id.choose_video, ::chooseVideos)
        onClick(R.id.whole_folder) {
            access.wholeFolder = findViewById<CheckBox>(R.id.whole_folder).isChecked
            render()
        }
        onClick(R.id.forget) {
            ShareService.stop(this)
            access.forget()
            render()
        }
        Diagnostics.attach(this, findViewById<LinearLayout>(R.id.content), access)
    }

    override fun onStart() {
        super.onStart()
        ShareStatus.observe(onState)
    }

    override fun onStop() {
        ShareStatus.remove(onState)
        super.onStop()
    }

    override fun onDestroy() {
        background.shutdownNow()
        super.onDestroy()
    }

    private fun onClick(id: Int, action: () -> Unit) = findViewById<View>(id).setOnClickListener { action() }

    private fun start() {
        // Sharing works without it, but then the Stop button in the notification is hidden.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !askedForNotifications
        ) {
            askedForNotifications = true
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
            return
        }
        ShareService.start(this)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_NOTIFICATIONS) ShareService.start(this)
    }

    private fun chooseFolder() = pick(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQUEST_FOLDER)

    private fun chooseVideos() = pick(
        Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("video/*")
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true),
        REQUEST_VIDEOS,
    )

    private fun pick(intent: Intent, request: Int) {
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        try {
            startActivityForResult(intent, request)
        } catch (_: ActivityNotFoundException) {
            toast(R.string.picker_missing)
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data == null) return
        // What is on the network must never differ from what the screen says.
        ShareService.stop(this)
        when (requestCode) {
            REQUEST_FOLDER -> data.data?.let {
                access.saveFolder(it, data.flags)
                browseFolder(emptyList())
            }
            REQUEST_VIDEOS -> access.addVideos(data.selectedUris(), data.flags)
        }
        render()
    }

    private fun Intent.selectedUris(): List<Uri> {
        val clip = clipData ?: return listOfNotNull(data)
        return (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
    }

    /** Lets the user pick one video, opening subfolders one level at a time. */
    private fun browseFolder(path: List<String>) {
        val tree = access.folder ?: return
        load({ SafSource.folder(contentResolver, tree, true).list(path.lastOrNull()).entries }) { entries ->
            val shown = entries.filter { it.isContainer || VideoTypes.resolve(it.mimeType, it.title) != null }
            if (shown.isEmpty() && path.isEmpty()) {
                toast(R.string.folder_empty)
                return@load
            }
            val dialog = AlertDialog.Builder(this)
                .setTitle(R.string.choose_folder_video)
                .setItems(shown.map { if (it.isContainer) "${it.title}/" else it.title }.toTypedArray()) { _, index ->
                    val entry = shown[index]
                    if (entry.isContainer) browseFolder(path + entry.id) else selectFolderVideo(entry)
                }
                .setNegativeButton(R.string.cancel, null)
            if (path.isNotEmpty()) dialog.setNeutralButton(R.string.back) { _, _ -> browseFolder(path.dropLast(1)) }
            dialog.show()
        }
    }

    private fun selectFolderVideo(entry: MediaEntry) {
        access.folderVideo = entry.id
        access.wholeFolder = false
        render()
    }

    private fun render() {
        val state = ShareStatus.state
        val editable = state is ShareState.Off
        text(
            R.id.status,
            when (state) {
                is ShareState.Off -> getString(state.reason.message)
                ShareState.Starting -> getString(R.string.status_starting)
                is ShareState.On -> getString(R.string.status_on, state.deviceName) +
                    if (state.metered) "\n" + getString(R.string.status_metered) else ""
            },
        )
        val folder = access.folder
        findViewById<Button>(R.id.start).isEnabled = editable && access.selection != null
        findViewById<Button>(R.id.stop).isEnabled = !editable
        listOf(R.id.choose_folder, R.id.choose_folder_video, R.id.choose_video, R.id.whole_folder)
            .forEach { findViewById<View>(it).isEnabled = editable }
        findViewById<View>(R.id.choose_folder_video).visibility = if (folder != null) View.VISIBLE else View.GONE
        findViewById<CheckBox>(R.id.whole_folder).apply {
            visibility = if (folder != null) View.VISIBLE else View.GONE
            isChecked = access.wholeFolder
        }
        renderSource(folder)
    }

    private fun renderSource(folder: Uri?) {
        val videos = access.videos
        if (folder == null && videos.isEmpty()) {
            text(R.id.source, getString(R.string.source_none))
            text(R.id.visible, getString(R.string.visible_nothing))
            return
        }
        val label = accessLabel(if (folder != null) listOf(folder) else videos)
        text(
            R.id.source,
            if (folder != null) getString(R.string.source_folder, "…", label)
            else resources.getQuantityString(R.plurals.source_videos, videos.size, videos.size, label),
        )
        val selection = access.selection
        text(
            R.id.visible,
            getString(
                when (selection) {
                    null -> R.string.visible_nothing
                    is Selection.WholeFolder -> R.string.visible_folder
                    else -> R.string.loading
                },
            ),
        )
        val documents = SafDocuments(contentResolver)
        if (folder != null) {
            val root = DocumentsContract.buildDocumentUriUsingTree(folder, DocumentsContract.getTreeDocumentId(folder))
            load({ documents.metadata(root).title }, quiet = true) {
                if (access.folder == folder) text(R.id.source, getString(R.string.source_folder, it, label))
            }
        }
        val items = when (selection) {
            is Selection.Videos -> selection.uris
            is Selection.FolderVideo -> listOf(DocumentsContract.buildDocumentUriUsingTree(selection.tree, selection.documentId))
            else -> return
        }
        load({ items.map { documents.metadata(it).title } }, quiet = true) {
            if (access.selection == selection) text(R.id.visible, getString(R.string.visible_items, it.joinToString("\n")))
        }
    }

    private fun accessLabel(uris: List<Uri>): String {
        val kinds = uris.map(access::accessTo)
        return getString(
            when {
                AccessKind.LOST in kinds -> R.string.access_lost
                AccessKind.SESSION_ONLY in kinds -> R.string.access_session
                else -> R.string.access_persistent
            },
        )
    }

    /** Runs a provider call off the main thread and delivers its result while the screen exists. */
    private fun <T> load(work: () -> T, quiet: Boolean = false, onResult: (T) -> Unit) {
        background.execute {
            val result = try {
                Result.success(work())
            } catch (e: IOException) {
                Result.failure(e)
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                result.onSuccess(onResult).onFailure { if (!quiet) toast(R.string.error_source) }
            }
        }
    }

    private fun text(id: Int, value: String) {
        findViewById<TextView>(id).text = value
    }

    private fun toast(message: Int) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    private companion object {
        const val REQUEST_FOLDER = 1
        const val REQUEST_VIDEOS = 2
        const val REQUEST_NOTIFICATIONS = 3

        /** Asked at most once per process, so a refusal is respected. */
        var askedForNotifications = false
    }
}
