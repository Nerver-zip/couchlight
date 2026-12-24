package dev.cloudtv.app

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri

/** How long the app may keep using something the user picked. */
enum class AccessKind { PERSISTENT, SESSION_ONLY, LOST }

/** Remembers the user's selections privately and keeps them in step with the real URI grants. */
class AccessStore(context: Context) {
    private val resolver: ContentResolver = context.applicationContext.contentResolver
    private val prefs = context.applicationContext.getSharedPreferences("access", Context.MODE_PRIVATE)

    val folder: Uri? get() = prefs.getString(KEY_FOLDER, null)?.let(Uri::parse)

    /** Selected videos in the order they were picked. */
    val videos: List<Uri>
        get() = prefs.getString(KEY_VIDEOS, null)?.split('\n')?.filter(String::isNotEmpty)?.map(Uri::parse).orEmpty()

    fun saveFolder(uri: Uri, offeredFlags: Int): AccessKind {
        val previous = folder
        val kind = take(uri, offeredFlags)
        prefs.edit().putString(KEY_FOLDER, uri.toString()).apply()
        if (previous != null && previous != uri) release(previous)
        return kind
    }

    fun addVideos(uris: List<Uri>, offeredFlags: Int): AccessKind {
        val kinds = uris.map { take(it, offeredFlags) }
        val merged = LinkedHashSet(videos.map(Uri::toString)).apply { addAll(uris.map(Uri::toString)) }
        prefs.edit().putString(KEY_VIDEOS, merged.joinToString("\n")).apply()
        return if (kinds.all { it == AccessKind.PERSISTENT }) AccessKind.PERSISTENT else AccessKind.SESSION_ONLY
    }

    fun isPersisted(uri: Uri): Boolean =
        resolver.persistedUriPermissions.any { it.isReadPermission && it.uri == uri }

    /** Releases every grant and forgets every selection. */
    fun forget() {
        resolver.persistedUriPermissions.forEach { release(it.uri) }
        prefs.edit().clear().apply()
    }

    private fun take(uri: Uri, offeredFlags: Int): AccessKind {
        val offered = offeredFlags and Intent.FLAG_GRANT_READ_URI_PERMISSION
        if (offered == 0 || offeredFlags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION == 0) {
            return AccessKind.SESSION_ONLY
        }
        return try {
            resolver.takePersistableUriPermission(uri, offered)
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
    }
}
