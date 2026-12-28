package com.hesier.lumy.ui.widget

import coil.request.ImageRequest
import com.hesier.lumy.core.ServerKind
import com.hesier.lumy.LumyApp
import com.hesier.lumy.core.MediaServer

// Coil passes this identifier to the call factory, which strips it before sending the request.
internal const val ARTWORK_SERVER_HEADER = "X-Lumy-Artwork-Server"

internal fun ImageRequest.Builder.serverArtwork(server: MediaServer): ImageRequest.Builder {
    // fnOS authenticates via headers, so different accounts can have identical image URLs.
    val id = LumyApp.instance.artworkServerId(server)
    if (id != null && server.session.kind == ServerKind.FNOS) {
        diskCacheKey("$id:${server.session.userId}:${build().data}")
    }
    return serverArtwork(id)
}

internal fun ImageRequest.Builder.serverArtwork(id: String?): ImageRequest.Builder =
    if (id == null) this else addHeader(ARTWORK_SERVER_HEADER, id).setParameter(ARTWORK_SERVER_HEADER, id, id)
