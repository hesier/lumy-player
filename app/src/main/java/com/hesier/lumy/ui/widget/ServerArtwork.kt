package com.hesier.lumy.ui.widget

import coil.request.ImageRequest
import com.hesier.lumy.LumyApp
import com.hesier.lumy.core.MediaServer

// Coil passes this identifier to the call factory, which strips it before sending the request.
internal const val ARTWORK_SERVER_HEADER = "X-Lumy-Artwork-Server"

internal fun ImageRequest.Builder.serverArtwork(server: MediaServer): ImageRequest.Builder =
    serverArtwork(LumyApp.instance.artworkServerId(server))

internal fun ImageRequest.Builder.serverArtwork(id: String?): ImageRequest.Builder =
    if (id == null) this else addHeader(ARTWORK_SERVER_HEADER, id)
