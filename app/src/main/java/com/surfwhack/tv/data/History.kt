package com.surfwhack.tv.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import java.io.File

/**
 * What has been watched: the ids of everything seen (to hide repeats) and the most
 * recent items in full (the History page, and "pick up where you left off").
 * Saved to disk a few seconds after changes, off the main thread.
 */
class History(dir: File, private val scope: CoroutineScope) {
    private val seenFile = File(dir, "seen.txt")
    private val recentFile = File(dir, "history.json")

    private val seen = LinkedHashSet<String>()
    private val recent = ArrayList<MediaItem>()
    private var saveJob: Job? = null

    init {
        runCatching { if (seenFile.exists()) seenFile.forEachLine { if (it.isNotBlank()) seen.add(it.trim()) } }
        runCatching {
            if (recentFile.exists()) {
                val arr = JSONArray(recentFile.readText())
                for (i in 0 until arr.length()) runCatching { recent.add(MediaItem.fromJson(arr.getJSONObject(i))) }
            }
        }
    }

    fun isSeen(id: String) = id in seen

    /** Newest first. */
    val items: List<MediaItem> get() = recent.toList()

    val last: MediaItem? get() = recent.firstOrNull()

    fun markWatched(item: MediaItem) {
        seen.remove(item.id); seen.add(item.id)
        while (seen.size > MAX_SEEN) seen.remove(seen.first())
        recent.removeAll { it.id == item.id }
        recent.add(0, item)
        while (recent.size > MAX_RECENT) recent.removeAt(recent.size - 1)
        scheduleSave()
    }

    fun clear() {
        seen.clear(); recent.clear()
        scheduleSave()
    }

    private fun scheduleSave() {
        if (saveJob?.isActive == true) return
        saveJob = scope.launch {
            delay(3000)
            val seenText = seen.joinToString("\n")
            val recentJson = JSONArray().apply { recent.forEach { put(it.toJson()) } }.toString()
            launch(Dispatchers.IO) {
                runCatching { write(seenFile, seenText); write(recentFile, recentJson) }
            }
        }
    }

    private fun write(f: File, text: String) {
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(text)
        tmp.renameTo(f)
    }

    companion object {
        private const val MAX_SEEN = 20_000
        private const val MAX_RECENT = 300
    }
}
