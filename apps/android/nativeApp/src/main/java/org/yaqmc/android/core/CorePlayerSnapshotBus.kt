package org.yaqmc.android.core

import java.util.concurrent.CopyOnWriteArrayList
import org.json.JSONArray
import org.json.JSONObject

internal data class ParsedPlayerSnapshot(
    val json: JSONObject,
    val queueSignature: String,
) {
    companion object {
        fun computeQueueSignature(queue: JSONArray?, entries: JSONArray?): String {
            if (queue == null || queue.length() == 0) return ""
            val length = queue.length()
            val builder = StringBuilder(length * 48)
            builder.append(length).append('|')
            for (index in 0 until length) {
                val entryId = entries?.optJSONObject(index)?.optString("id", "").orEmpty()
                val song = queue.optJSONObject(index)
                builder.append(entryId).append(':')
                if (song != null) {
                    builder.append(song.optString("id", "")).append(':')
                        .append(song.optString("title", "")).append(':')
                        .append(song.optLong("durationMs", 0L)).append(':')
                        .append(if (song.optBoolean("isFavorite")) '1' else '0').append(':')
                        .append(song.optJSONObject("artwork")?.optString("src", "").orEmpty()).append(':')
                    val unavailable = song.optJSONArray("unavailableQualities")
                    if (unavailable != null) {
                        for (qIndex in 0 until unavailable.length()) {
                            if (qIndex > 0) builder.append(',')
                            builder.append(unavailable.optString(qIndex, ""))
                        }
                    }
                }
                builder.append('\u001f')
            }
            return builder.toString()
        }

        fun fromJson(json: JSONObject): ParsedPlayerSnapshot = ParsedPlayerSnapshot(
            json = json,
            queueSignature = computeQueueSignature(json.optJSONArray("queue"), json.optJSONArray("queueEntries")),
        )

        fun parse(rawJson: String): ParsedPlayerSnapshot? =
            runCatching { fromJson(JSONObject(rawJson)) }.getOrNull()
    }
}

/**
 * Single-parse fan-out bus for `player://snapshot` events.
 *
 * Kept separate from [CoreManager] so reflection-based contract checks on [CoreManager.Callback]
 * and [CoreManager] nested classes remain unchanged.
 */
internal object CorePlayerSnapshotBus {
    private val listeners = CopyOnWriteArrayList<(ParsedPlayerSnapshot) -> Unit>()

    fun addListener(listener: (ParsedPlayerSnapshot) -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: (ParsedPlayerSnapshot) -> Unit) {
        listeners.remove(listener)
    }

    fun hasListeners(): Boolean = listeners.isNotEmpty()

    fun dispatchRaw(rawJson: String): ParsedPlayerSnapshot? {
        if (listeners.isEmpty()) return null
        val parsed = ParsedPlayerSnapshot.parse(rawJson) ?: return null
        dispatchParsed(parsed)
        return parsed
    }

    fun dispatchParsed(snapshot: ParsedPlayerSnapshot) {
        for (listener in listeners) {
            listener(snapshot)
        }
    }

    internal fun clearForTest() {
        listeners.clear()
    }
}
