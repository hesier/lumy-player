package com.hesier.lumy.fnos

import com.hesier.lumy.core.LibraryQuery
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

internal class FnOsCatalog(val items: List<BaseItem>) {
    // Reverse insertion preserves the first match across both kinds of IDs.
    private val byId = buildMap {
        for (item in items.asReversed()) {
            put(item.id, item)
            item.mediaSources.forEach { put(it.id, item) }
        }
    }

    fun match(row: JsonObject): BaseItem? {
        val id = row["guid"]?.jsonPrimitive?.content ?: return null
        return byId[id]?.withFnOsState(row)
    }

    // Keep just one full result per catalog, sharing its TTL and mutation invalidations.
    private val lock = Mutex()
    private var cached: Pair<LibraryQuery, List<BaseItem>>? = null

    suspend fun filtered(query: LibraryQuery, load: suspend () -> List<BaseItem>): List<BaseItem> =
        lock.withLock {
            cached?.takeIf { it.first == query }?.second ?: load().also { cached = query to it }
        }
}
