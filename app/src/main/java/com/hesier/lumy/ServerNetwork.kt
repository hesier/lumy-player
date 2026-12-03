package com.hesier.lumy

import com.hesier.lumy.data.DanmakuServices
import com.hesier.lumy.net.NetworkProxyRouting
import com.hesier.lumy.fnos.FnOsClient
import com.hesier.lumy.fnos.FnOsConnector
import com.hesier.lumy.jellyfin.JellyfinClient
import com.hesier.lumy.jellyfin.JellyfinConnector
import com.hesier.lumy.plex.PlexAccount
import com.hesier.lumy.plex.PlexClient
import com.hesier.lumy.plex.PlexConnectionResolver
import okhttp3.OkHttpClient

internal class ServerNetwork(app: LumyApp, baseHttp: OkHttpClient, routing: NetworkProxyRouting) {
    val http = routing.configure(baseHttp.newBuilder()).build()
    val danmakuHttp by lazy { routing.configure(DanmakuServices.clientBuilder()).build() }
    val plex = PlexClient(app.plex.info, http).also { it.language = app.plex.language }
    val jellyfin = JellyfinClient(app.jellyfin.info, http)
    val fnos = FnOsClient(app.fnos.info, http)
    val plexAccount = PlexAccount(plex)
    val plexResolver = PlexConnectionResolver(plex)
    val jellyfinConnector = JellyfinConnector(jellyfin)
    val fnosConnector = FnOsConnector(fnos)
}
