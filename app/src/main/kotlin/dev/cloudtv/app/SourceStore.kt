package dev.cloudtv.app

import android.content.Context
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** One place the user chose to watch from: a folder, or videos picked one by one. */
data class SourceRef(
    /** Random and stable. TVs see ids derived from it. */
    val id: String,
    val provider: String,
    val title: String,
    /** Null when single videos were chosen. Only the provider may interpret it. */
    val folder: String?,
    val videos: List<String> = emptyList(),
) {
    companion object {
        fun folder(provider: String, folder: String, title: String) = SourceRef(newId(), provider, title, folder)

        fun videos(provider: String, videos: List<String>) = SourceRef(newId(), provider, "", null, videos)

        private fun newId() = UUID.randomUUID().toString().take(13)
    }
}

/**
 * The list with [ref] in it. A place is listed once, and all single videos form one place.
 * [insteadOf] is the id of a place that stopped working. What the user picked takes its position.
 */
fun List<SourceRef>.adding(ref: SourceRef, insteadOf: String? = null): List<SourceRef> {
    val same = firstOrNull { it.provider == ref.provider && it.folder == ref.folder }
    val broken = firstOrNull { it.id == insteadOf }
    return when {
        broken != null && (same == null || same == broken) -> map { if (it == broken) ref.copy(id = broken.id) else it }
        broken != null -> (this - broken).adding(ref)
        same == null -> this + ref
        else -> map { if (it == same) it.copy(title = ref.title, videos = (it.videos + ref.videos).distinct()) else it }
    }
}

/** Remembers the chosen sources, in the order they were added. */
class SourceStore(context: Context) {
    private val prefs = context.getSharedPreferences("sources", Context.MODE_PRIVATE)
    private val current = MutableStateFlow(read())
    val sources: StateFlow<List<SourceRef>> = current

    @Synchronized
    fun add(ref: SourceRef, insteadOf: String? = null) = write(current.value.adding(ref, insteadOf))

    @Synchronized
    fun insert(index: Int, ref: SourceRef) {
        if (current.value.none { it.id == ref.id }) {
            write(current.value.toMutableList().apply { add(index.coerceIn(0, size), ref) })
        }
    }

    @Synchronized
    fun remove(id: String) = write(current.value.filter { it.id != id })

    @Synchronized
    fun removeProvider(provider: String) = write(current.value.filter { it.provider != provider })

    private fun write(next: List<SourceRef>) {
        val array = JSONArray()
        next.forEach { ref ->
            array.put(
                JSONObject().put("id", ref.id).put("provider", ref.provider).put("title", ref.title)
                    .putOpt("folder", ref.folder).put("videos", JSONArray(ref.videos)),
            )
        }
        prefs.edit().putString(KEY, array.toString()).apply()
        current.value = next
    }

    private fun read(): List<SourceRef> = try {
        val array = JSONArray(prefs.getString(KEY, null) ?: "[]")
        (0 until array.length()).map { index ->
            val item = array.getJSONObject(index)
            val videos = item.getJSONArray("videos")
            SourceRef(
                item.getString("id"), item.getString("provider"), item.getString("title"),
                if (item.has("folder")) item.getString("folder") else null,
                (0 until videos.length()).map(videos::getString),
            )
        }
    } catch (_: JSONException) {
        emptyList()
    }

    private companion object {
        const val KEY = "list"
    }
}
