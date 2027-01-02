package org.yaqmc.android.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CorePlayerSnapshotBusTest {
    @After fun tearDown() {
        CorePlayerSnapshotBus.clearForTest()
    }

    @Test fun dispatchRawSkipsParsingWhenNoListenersAreRegistered() {
        // Malformed JSON is ignored without error when nobody listens.
        assertNull(CorePlayerSnapshotBus.dispatchRaw("{not-json"))
    }

    @Test fun dispatchRawFansOutSingleParsedInstanceToAllListeners() {
        val seen = mutableListOf<ParsedPlayerSnapshot>()
        val first: (ParsedPlayerSnapshot) -> Unit = { seen += it }
        val second: (ParsedPlayerSnapshot) -> Unit = { seen += it }
        CorePlayerSnapshotBus.addListener(first)
        CorePlayerSnapshotBus.addListener(second)

        val raw = JSONObject()
            .put("playbackState", "playing")
            .put("queue", JSONArray().put(JSONObject().put("id", "s1").put("title", "Song 1")))
            .toString()
        val dispatched = CorePlayerSnapshotBus.dispatchRaw(raw)

        assertEquals(2, seen.size)
        assertEquals(dispatched, seen[0])
        assertEquals(true, seen[0] === seen[1])
        CorePlayerSnapshotBus.removeListener(first)
        CorePlayerSnapshotBus.removeListener(second)
    }

    @Test fun queueSignatureTracksOrderMetadataFavoriteAndUnavailableQualities() {
        fun snapshot(
            id: String = "s1",
            title: String = "Song",
            durationMs: Long = 1000L,
            favorite: Boolean = false,
            artwork: String = "https://img/1.jpg",
            unavailable: List<String> = emptyList(),
            entryId: String = "e1",
        ): ParsedPlayerSnapshot {
            val song = JSONObject()
                .put("id", id)
                .put("title", title)
                .put("durationMs", durationMs)
                .put("isFavorite", favorite)
                .put("artwork", JSONObject().put("src", artwork))
                .put("unavailableQualities", JSONArray(unavailable))
            return ParsedPlayerSnapshot.fromJson(
                JSONObject()
                    .put("queue", JSONArray().put(song))
                    .put("queueEntries", JSONArray().put(JSONObject().put("id", entryId))),
            )
        }

        val base = snapshot()
        assertEquals(base.queueSignature, snapshot().queueSignature)
        assertNotEquals(base.queueSignature, snapshot(id = "s2").queueSignature)
        assertNotEquals(base.queueSignature, snapshot(title = "Other").queueSignature)
        assertNotEquals(base.queueSignature, snapshot(durationMs = 2000L).queueSignature)
        assertNotEquals(base.queueSignature, snapshot(favorite = true).queueSignature)
        assertNotEquals(base.queueSignature, snapshot(artwork = "https://img/2.jpg").queueSignature)
        assertNotEquals(base.queueSignature, snapshot(unavailable = listOf("master")).queueSignature)
        assertNotEquals(base.queueSignature, snapshot(entryId = "e2").queueSignature)
    }
}
