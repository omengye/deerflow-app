package com.deerflow.app.data.schedule

import com.deerflow.app.data.waku.WakuCatalogSync
import com.deerflow.app.data.waku.string
import kotlinx.serialization.json.JsonObject

enum class ScheduleView { CHAT, HISTORY, OTHER }

data class ScheduleAlert(
    val profileKey: String,
    val threadId: String?,
    val pending: Boolean = false,
    val sourceSessionId: String? = null,
)

/** Badges are local to this phone. Notification deduplication lives in ScheduleJournal. */
internal class ScheduleNotices {
    val unreadThreads = mutableSetOf<String>()
    var unreadHistory = false

    fun markUnread(threadId: String?) {
        if (threadId == null) unreadHistory = true else unreadThreads.add(threadId)
    }
}

internal sealed interface ScheduleLookup {
    data class Found(val threadId: String) : ScheduleLookup
    data object Incomplete : ScheduleLookup
    data object Missing : ScheduleLookup
}

/**
 * List projections omit provider_cursor. Probe uncached rows in bounded batches only
 * while a delivery needs them. Keep just the mapping (never entire transcripts).
 */
internal class ScheduleSessionIndex {
    private data class Entry(val fingerprint: WakuCatalogSync.Fingerprint, val nativeId: String?)
    private val checked = mutableMapOf<String, Entry>()

    suspend fun find(
        source: String,
        catalog: Map<String, JsonObject>,
        cached: Map<String, String>,
        hydrate: suspend (String) -> JsonObject,
    ): ScheduleLookup {
        if (source.isBlank()) return ScheduleLookup.Missing
        checked.keys.retainAll(catalog.keys)
        val unknown = mutableListOf<String>()
        for ((id, summary) in catalog) {
            if (summary.string("provider") != "deerFlow" || id.startsWith("legacy:")) continue
            val known = cached[id] ?: ScheduleMessages.nativeId(summary)
            if (known == source) return ScheduleLookup.Found(id)
            if (known != null) continue
            val entry = checked[id]
            if (entry == null || entry.fingerprint != WakuCatalogSync.fingerprint(summary)) {
                unknown += id
            } else if (entry.nativeId == source) return ScheduleLookup.Found(id)
        }
        for (id in unknown.take(8)) {
            val detail = hydrate(id)
            require(detail.string("id") == id && detail.string("provider") == "deerFlow")
            val nativeId = ScheduleMessages.nativeId(detail)
            checked[id] = Entry(WakuCatalogSync.fingerprint(catalog.getValue(id)), nativeId)
            if (nativeId == source) return ScheduleLookup.Found(id)
        }
        return if (unknown.size > 8) ScheduleLookup.Incomplete else ScheduleLookup.Missing
    }

    fun invalidate(id: String) { checked.remove(id) }
}
