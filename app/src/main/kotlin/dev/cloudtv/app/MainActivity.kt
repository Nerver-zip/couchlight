package dev.cloudtv.app

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private lateinit var access: AccessStore

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.main)
        access = AccessStore(this)
        findViewById<Button>(R.id.choose_folder).setOnClickListener { chooseFolder() }
        findViewById<Button>(R.id.choose_video).setOnClickListener { chooseVideos() }
        findViewById<Button>(R.id.forget).setOnClickListener {
            access.forget()
            render()
        }
        Diagnostics.attach(this, findViewById<ViewGroup>(R.id.content), access)
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun chooseFolder() = launch(
        Intent(Intent.ACTION_OPEN_DOCUMENT_TREE),
        REQUEST_FOLDER,
    )

    private fun chooseVideos() = launch(
        Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("video/*")
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true),
        REQUEST_VIDEOS,
    )

    private fun launch(intent: Intent, request: Int) {
        intent.addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION,
        )
        try {
            startActivityForResult(intent, request)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.picker_missing, Toast.LENGTH_LONG).show()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data == null) {
            Toast.makeText(this, R.string.selection_cancelled, Toast.LENGTH_SHORT).show()
            return
        }
        when (requestCode) {
            REQUEST_FOLDER -> data.data?.let { access.saveFolder(it, data.flags) }
            REQUEST_VIDEOS -> access.addVideos(data.selectedUris(), data.flags)
        }
        render()
    }

    private fun Intent.selectedUris(): List<Uri> {
        val clip = clipData ?: return listOfNotNull(data)
        return (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
    }

    private fun render() {
        val folder = access.folder
        findViewById<TextView>(R.id.folder_status).text =
            if (folder == null) getString(R.string.folder_none)
            else getString(R.string.folder_status, folder.authority, label(folder))
        val videos = access.videos
        findViewById<TextView>(R.id.video_status).text =
            if (videos.isEmpty()) getString(R.string.videos_none)
            else videos.withIndex().joinToString("\n") { (i, uri) -> "#${i + 1} ${uri.authority} · ${label(uri)}" }
    }

    private fun label(uri: Uri): String = getString(
        when {
            access.isPersisted(uri) -> R.string.access_persistent
            checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) ==
                PackageManager.PERMISSION_GRANTED -> R.string.access_session
            else -> R.string.access_lost
        },
    )

    private companion object {
        const val REQUEST_FOLDER = 1
        const val REQUEST_VIDEOS = 2
    }
}
