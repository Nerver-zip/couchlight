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
import dev.cloudtv.core.DriveApiSource
import dev.cloudtv.core.MediaEntry
import dev.cloudtv.core.MediaSource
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
        onClick(R.id.connect_drive, ::connectDrive)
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
        if (requestCode == REQUEST_DRIVE) {
            if (resultCode == RESULT_OK) authorizeDrive(mayAsk = false) else toast(R.string.drive_not_connected)
            return
        }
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
        val folder = access.folder ?: return
        load({ sourceOf(folder).list(path.lastOrNull()).entries }) { entries ->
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

    private fun sourceOf(folder: FolderRef): MediaSource = when (folder) {
        is FolderRef.Saf -> SafSource.folder(contentResolver, folder.tree, access.isPersisted(folder.tree))
        is FolderRef.Drive -> DriveAuth(this).source(folder.id)
    }

    /** The scope is broader than the use, so that is said before Google asks for consent. */
    private fun connectDrive() {
        AlertDialog.Builder(this)
            .setTitle(R.string.connect_drive)
            .setMessage(R.string.drive_explanation)
            .setPositiveButton(R.string.continue_label) { _, _ -> authorizeDrive(mayAsk = true) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun authorizeDrive(mayAsk: Boolean) {
        load({ DriveAuth(this).request() }, onFailure = { toast(R.string.error_drive_setup) }) { consent ->
            when {
                consent == null -> chooseDriveFolder(emptyList())
                mayAsk -> startIntentSenderForResult(consent.intentSender, REQUEST_DRIVE, null, 0, 0, 0)
                else -> toast(R.string.error_drive_setup)
            }
        }
    }

    /** An empty [path] offers the two places where a folder can be. */
    private fun chooseDriveFolder(path: List<MediaEntry>) {
        if (path.isEmpty()) {
            val places = listOf(DriveApiSource.MY_DRIVE to R.string.my_drive, DRIVE_SHARED to R.string.shared_with_me)
            AlertDialog.Builder(this)
                .setTitle(R.string.choose_drive_folder)
                .setItems(places.map { getString(it.second) }.toTypedArray()) { _, index ->
                    val (id, title) = places[index]
                    chooseDriveFolder(listOf(MediaEntry(id, getString(title), "", isContainer = true)))
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
            return
        }
        val current = path.last()
        load({
            val drive = DriveAuth(this).source(DriveApiSource.MY_DRIVE)
            if (current.id == DRIVE_SHARED) drive.sharedFolders() else drive.folders(current.id)
        }) { folders ->
            val dialog = AlertDialog.Builder(this)
                .setTitle(current.title)
                .setItems(folders.map { it.title }.toTypedArray()) { _, index -> chooseDriveFolder(path + folders[index]) }
                .setNeutralButton(R.string.back) { _, _ -> chooseDriveFolder(path.dropLast(1)) }
                .setNegativeButton(R.string.cancel, null)
            // Whole roots are refused on purpose: the user has to pick a folder.
            if (path.size > 1) {
                dialog.setPositiveButton(R.string.use_folder) { _, _ ->
                    ShareService.stop(this)
                    access.saveDriveFolder(current.id, current.title)
                    render()
                    browseFolder(emptyList())
                }
            }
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
        listOf(R.id.choose_folder, R.id.choose_folder_video, R.id.choose_video, R.id.whole_folder, R.id.connect_drive)
            .forEach { findViewById<View>(it).isEnabled = editable }
        findViewById<View>(R.id.choose_folder_video).visibility = if (folder != null) View.VISIBLE else View.GONE
        findViewById<CheckBox>(R.id.whole_folder).apply {
            visibility = if (folder != null) View.VISIBLE else View.GONE
            isChecked = access.wholeFolder
        }
        renderSource(folder)
    }

    private fun renderSource(folder: FolderRef?) {
        val videos = access.videos
        if (folder == null && videos.isEmpty()) {
            text(R.id.source, getString(R.string.source_none))
            text(R.id.visible, getString(R.string.visible_nothing))
            return
        }
        when (folder) {
            null -> text(R.id.source, resources.getQuantityString(R.plurals.source_videos, videos.size, videos.size, accessLabel(videos)))
            is FolderRef.Drive -> text(R.id.source, getString(R.string.source_drive, folder.title))
            is FolderRef.Saf -> {
                val label = accessLabel(listOf(folder.tree))
                text(R.id.source, getString(R.string.source_folder, "…", label))
                val root = DocumentsContract.buildDocumentUriUsingTree(folder.tree, DocumentsContract.getTreeDocumentId(folder.tree))
                load({ SafDocuments(contentResolver).metadata(root).title }, onFailure = {}) {
                    if (access.folder == folder) text(R.id.source, getString(R.string.source_folder, it, label))
                }
            }
        }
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
        val titles: () -> List<String> = when (selection) {
            is Selection.Videos -> { -> selection.uris.map { SafDocuments(contentResolver).metadata(it).title } }
            is Selection.FolderVideo -> { -> listOf(sourceOf(selection.folder).entry(selection.documentId).title) }
            else -> return
        }
        load(titles, onFailure = { text(R.id.visible, getString(R.string.visible_unknown)) }) {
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
    private fun <T> load(work: () -> T, onFailure: () -> Unit = { toast(R.string.error_source) }, onResult: (T) -> Unit) {
        background.execute {
            val result = try {
                Result.success(work())
            } catch (e: IOException) {
                Result.failure(e)
            }
            runOnUiThread {
                if (!isDestroyed) result.onSuccess(onResult).onFailure { onFailure() }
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
        const val REQUEST_DRIVE = 4
        const val DRIVE_SHARED = "shared"

        /** Asked at most once per process, so a refusal is respected. */
        var askedForNotifications = false
    }
}
