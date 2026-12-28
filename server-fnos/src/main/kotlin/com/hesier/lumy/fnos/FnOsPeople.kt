package com.hesier.lumy.fnos

import com.hesier.lumy.core.MediaDetail
import com.hesier.lumy.core.MediaItem
import com.hesier.lumy.core.MediaType
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull

internal suspend fun FnOsNativeClient.withPeople(id: String, detail: MediaDetail): MediaDetail {
    if (detail.item.type !in listOf(MediaType.MOVIE, MediaType.SHOW, MediaType.EPISODE)) return detail
    val data = runCatching { post("person/list/$id", buildJsonObject {}) }.getOrElse {
        // Older servers may only supply compatibility credits.
        currentCoroutineContext().ensureActive()
        return detail
    }
    val rows = (data as? JsonObject)?.get("list") as? JsonArray ?: return detail
    val people = rows.filterIsInstance<JsonObject>()
    val directors = people.filter { it.text("job") == "Director" }.mapNotNull { it.text("name") }
    val actors = people.mapNotNull { it.actor() }.distinctBy { it.id }
    return detail.copy(
        directors = directors.ifEmpty { detail.directors },
        cast = actors.map { it.title }.ifEmpty { detail.cast },
        people = actors.ifEmpty { detail.people },
    )
}

private fun JsonObject.actor(): MediaItem? {
    if (text("job") !in listOf("Actor", "GuestStar")) return null
    val profile = text("profile_path")?.takeIf { PROFILE_PATH.matches(it) }
    return MediaItem(
        id = text("person_guid") ?: return null,
        type = MediaType.PERSON,
        title = text("name") ?: return null,
        summary = text("role"),
        poster = profile?.let { "v/api/v1/sys/img$it" },
    )
}

private val PROFILE_PATH = Regex("""(?:/[\w-]+)+\.[\w]+""")

private fun JsonObject.text(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
