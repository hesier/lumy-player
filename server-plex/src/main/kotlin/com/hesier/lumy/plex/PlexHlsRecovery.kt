package com.hesier.lumy.plex

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** One segment loader, one Plex session. Media3 handles the first 404 and any failed recovery. */
class PlexHlsRecovery(private val master: String) {
    private val index = master.toHttpUrlOrNull()?.run {
        val id = queryParameter("session") ?: return@run null
        if (encodedPath.endsWith("/video/:/transcode/universal/start.m3u8")) resolve("session/$id/base/index.m3u8") else null
    }
    private var missing: String? = null
    private var attempts = 0

    fun loaded() { missing = null }

    fun recover(segment: String, get: (String) -> Int): Boolean {
        val playlist = index ?: return false
        if (segment != missing) {
            missing = segment
            attempts = 0
        }
        if (++attempts != 2) return false
        val url = segment.toHttpUrlOrNull() ?: return false
        if (!url.encodedPath.endsWith(".ts") || url.resolve("index.m3u8") != playlist) return false
        // A segment can be missing on a live playlist. Only restart a missing playlist.
        val variant = playlist.toString()
        return get(variant) == 404 && get(master) == 200 && get(variant) == 200
    }
}
