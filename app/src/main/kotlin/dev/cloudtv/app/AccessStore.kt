package dev.cloudtv.app

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID

/** How long the app may keep using something the user picked. */
enum class AccessKind { PERSISTENT, SESSION_ONLY, LOST }

/** A folder the user granted, either through the system picker or through the Drive API. */
sealed interface FolderRef {
    data class Saf(val tree: Uri) : FolderRef
    data class Drive(val id: String, val title: String) : FolderRef
}

/** Exactly what the user asked to show on the network. */
sealed interface Selection {
    data class Videos(val uris: List<Uri>) : Selection
    data class FolderVideo(val folder: FolderRef, val documentId: String) : Selection
    data class WholeFolder(val folder: FolderRef) : Selection
}

/** Remembers the user's selections privately and keeps them in step with the real URI grants. */
class AccessStore(context: Context) {
    private val app: Context = context.applicationContext
    private val resolver: ContentResolver = app.contentResolver
    private val prefs = app.getSharedPreferences("access", Context.MODE_PRIVATE)
    private val identity = app.getSharedPreferences("identity", Context.MODE_PRIVATE)

    val folder: FolderRef?
        get() {
            prefs.getString(KEY_FOLDER, null)?.let { return FolderRef.Saf(Uri.parse(it)) }
            val id = prefs.getString(KEY_DRIVE_FOLDER, null) ?: return null
            return FolderRef.Drive(id, prefs.getString(KEY_DRIVE_TITLE, null).orEmpty())
        }

    private val grantedUris: List<Uri> get() = listOfNotNull((folder as? FolderRef.Saf)?.tree) + videos

    /** The account that consented, so that later requests do not ask which one to use. */
    var driveAccount: String?
        get() = identity.getString(KEY_DRIVE_ACCOUNT, null)
        set(value) = identity.edit().putString(KEY_DRIVE_ACCOUNT, value).apply()

    /** Selected videos in the order they were picked. */
    val videos: List<Uri>
        get() = prefs.getString(KEY_VIDEOS, null)?.split('\n')?.filter(String::isNotEmpty)?.map(Uri::parse).orEmpty()

    /** Publishing everything under the folder is a separate choice that starts out off. */
    var wholeFolder: Boolean
        get() = prefs.getBoolean(KEY_WHOLE_FOLDER, false)
        set(value) = prefs.edit().putBoolean(KEY_WHOLE_FOLDER, value).apply()

    var folderVideo: String?
        get() = prefs.getString(KEY_FOLDER_VIDEO, null)
        set(value) = prefs.edit().putString(KEY_FOLDER_VIDEO, value).apply()

    val selection: Selection?
        get() {
            val chosen = folder ?: return videos.takeIf { it.isNotEmpty() }?.let(Selection::Videos)
            if (wholeFolder) return Selection.WholeFolder(chosen)
            return folderVideo?.let { Selection.FolderVideo(chosen, it) }
        }

    /** Replaces whatever was selected before. */
    fun saveFolder(uri: Uri, offeredFlags: Int): AccessKind {
        val kind = take(uri, offeredFlags)
        grantedUris.filter { it != uri }.forEach(::release)
        prefs.edit().clear().putString(KEY_FOLDER, uri.toString()).apply()
        return kind
    }

    /** Replaces whatever was selected before. */
    fun saveDriveFolder(id: String, title: String) {
        grantedUris.forEach(::release)
        prefs.edit().clear().putString(KEY_DRIVE_FOLDER, id).putString(KEY_DRIVE_TITLE, title).apply()
    }

    /** Adds to the videos picked before and drops a previously selected folder. */
    fun addVideos(uris: List<Uri>, offeredFlags: Int): AccessKind {
        val kinds = uris.map { take(it, offeredFlags) }
        val merged = LinkedHashSet(videos.map(Uri::toString)).apply { addAll(uris.map(Uri::toString)) }
        (folder as? FolderRef.Saf)?.let { release(it.tree) }
        prefs.edit().clear().putString(KEY_VIDEOS, merged.joinToString("\n")).apply()
        return if (kinds.all { it == AccessKind.PERSISTENT }) AccessKind.PERSISTENT else AccessKind.SESSION_ONLY
    }

    fun isPersisted(uri: Uri): Boolean =
        resolver.persistedUriPermissions.any { it.isReadPermission && it.uri == uri }

    fun accessTo(uri: Uri): AccessKind = when {
        isPersisted(uri) -> AccessKind.PERSISTENT
        app.checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) ==
            PackageManager.PERMISSION_GRANTED -> AccessKind.SESSION_ONLY
        else -> AccessKind.LOST
    }

    /** Releases every grant and forgets every selection. The device identity stays. */
    fun forget() {
        resolver.persistedUriPermissions.forEach { release(it.uri) }
        prefs.edit().clear().apply()
        driveAccount = null
    }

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

    private fun take(uri: Uri, offeredFlags: Int): AccessKind {
        val offered = offeredFlags and Intent.FLAG_GRANT_READ_URI_PERMISSION
        if (offered == 0 || offeredFlags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION == 0) {
            return AccessKind.SESSION_ONLY
        }
        return try {
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (isPersisted(uri)) AccessKind.PERSISTENT else AccessKind.SESSION_ONLY
        } catch (_: SecurityException) {
            AccessKind.SESSION_ONLY
        }
    }

    private fun release(uri: Uri) {
        try {
            resolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) {
            // Already gone.
        }
    }

    private companion object {
        const val KEY_FOLDER = "folder"
        const val KEY_VIDEOS = "videos"
        const val KEY_WHOLE_FOLDER = "wholeFolder"
        const val KEY_FOLDER_VIDEO = "folderVideo"
        const val KEY_DRIVE_FOLDER = "driveFolder"
        const val KEY_DRIVE_TITLE = "driveTitle"
        const val KEY_DRIVE_ACCOUNT = "driveAccount"
        const val KEY_UUID = "uuid"
        const val KEY_SECRET = "secret"
    }
}
