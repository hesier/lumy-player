package com.hesier.lumy

import android.app.Activity
import android.content.Intent
import android.util.Base64
import android.widget.Toast
import com.hesier.lumy.core.HttpStatusException
import com.hesier.lumy.core.MediaServer
import com.hesier.lumy.core.ServerKind
import com.hesier.lumy.data.SavedServer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.security.MessageDigest
import java.util.Collections
import java.util.WeakHashMap

/** Explicit search sources never change the selected home server. */
internal class MediaSourceSession private constructor(
    entry: SavedServer,
    initial: MediaServer,
    val explicit: Boolean,
) {
    private val app get() = LumyApp.instance
    private val reconnectLock = Mutex()
    var entry = entry
        private set
    private val stamp = entry.sourceStamp()
    private val connections = MutableStateFlow(initial)
    val changes: StateFlow<MediaServer> get() = connections
    val server: MediaServer get() = connections.value

    init {
        if (explicit) sourceStamps[initial] = stamp
    }

    fun isValid(): Boolean {
        if (!explicit) {
            val saved = app.currentEntry ?: return false
            if (saved.sourceStamp() != stamp) return false
            if (saved.session != entry.session) replaceConnection(app.currentServer() ?: return false)
            entry = saved
            return true
        }
        if (app.sourceSessions[entry.id] !== this) return false
        val saved = app.store.servers.firstOrNull { it.id == entry.id } ?: return false
        if (app.needsSearchUnlock(saved) || saved.sourceStamp() != stamp) return false
        if (saved.session != entry.session) replaceConnection(app.createServer(saved))
        entry = saved
        return true
    }

    /** Refresh the cached connection when the saved session changes in the store. */
    fun sync() {
        isValid()
    }

    private fun replaceConnection(next: MediaServer) {
        if (next === server) return
        if (explicit) sourceStamps[next] = stamp
        connections.value = next
    }

    fun matches(intent: Intent): Boolean {
        if (!isValid() || isExplicit(intent) != explicit) return false
        return !explicit || (intent.getStringExtra(SOURCE_ID) == entry.id && intent.getStringExtra(SOURCE_STAMP) == stamp)
    }

    fun attach(intent: Intent): Intent = if (explicit) intent.attachSource(entry.id, stamp) else intent

    suspend fun <T> withReconnect(block: suspend (MediaServer) -> T): T {
        if (!explicit) {
            return app.withReconnect { current ->
                checkSource()
                replaceConnection(current)
                block(current)
            }
        }
        checkSource()
        val result = try {
            block(server)
        } catch (error: IOException) {
            if (error is HttpStatusException || !reconnect()) throw error
            block(server)
        }
        checkSource()
        return result
    }

    private fun checkSource() {
        if (!isValid()) throw IOException(app.localizedContext().getString(R.string.no_server))
    }

    suspend fun reconnect(): Boolean = reconnectLock.withLock {
        if (!isValid()) return false
        if (!explicit) {
            if (!app.reconnect() || !isValid()) return false
            replaceConnection(app.currentServer() ?: return false)
            return true
        }
        if (server.isReachable()) return isValid()
        val token = entry.accountToken ?: return false
        if (entry.kind != ServerKind.PLEX || !isValid()) return false
        val network = app.serverNetwork(entry.id)
        val resource = runCatching { (network?.plexAccount ?: app.plexAccount).servers(token) }.getOrNull()
            ?.firstOrNull { it.clientIdentifier == entry.session.serverId } ?: return false
        val fresh = runCatching { (network?.plexResolver ?: app.plexResolver).resolve(resource) }.getOrNull() ?: return false
        if (!isValid()) return false
        // Keep the new address within this source, without invalidating the home snapshot.
        replaceConnection(app.createServer(entry.copy(session = fresh)))
        true
    }

    companion object {
        fun forEntry(entry: SavedServer): MediaSourceSession? {
            val app = LumyApp.instance
            val saved = app.store.servers.firstOrNull { it.id == entry.id } ?: return null
            if (app.needsSearchUnlock(saved) || saved.sourceStamp() != entry.sourceStamp()) return null
            val cached = app.sourceSessions[entry.id]
            if (cached?.isValid() == true) return cached
            return MediaSourceSession(saved, app.createServer(saved), true)
                .also { app.sourceSessions[entry.id] = it }
        }

        fun isExplicit(intent: Intent): Boolean = intent.hasExtra(SOURCE_ID) || intent.hasExtra(SOURCE_STAMP)

        fun resolve(activity: Activity): MediaSourceSession? {
            val app = LumyApp.instance
            val intent = activity.intent
            if (!isExplicit(intent)) {
                val entry = app.currentEntry ?: return null
                return MediaSourceSession(entry, app.currentServer() ?: return null, false)
            }
            val id = intent.getStringExtra(SOURCE_ID)
            val stamp = intent.getStringExtra(SOURCE_STAMP)
            val source = app.store.servers.firstOrNull { it.id == id && it.sourceStamp() == stamp }
                ?.let { forEntry(it) }
            if (source == null) Toast.makeText(activity, R.string.no_server, Toast.LENGTH_SHORT).show()
            return source
        }
    }
}

private const val SOURCE_ID = "com.hesier.lumy.search.entry"
private const val SOURCE_STAMP = "com.hesier.lumy.search.stamp"
private val sourceStamps = Collections.synchronizedMap(WeakHashMap<MediaServer, String>())

// Revalidate the original login after process recreation without putting credentials into Intents.
internal fun SavedServer.sourceStamp(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    // Plex can rotate both the server token and the address for the same signed-in member.
    val managedPlex = kind == ServerKind.PLEX && !accountToken.isNullOrBlank()
    val address = session.baseUrl.takeUnless { managedPlex }
    val credential = if (managedPlex) accountToken else session.token
    listOf(id, kind.name, session.serverId, address, session.userId, credential, plexHome?.userId, plexHome?.accountToken).forEach {
        digest.update("${it?.length}:$it".toByteArray())
    }
    return Base64.encodeToString(digest.digest(), Base64.NO_WRAP)
}

private fun Intent.attachSource(id: String, stamp: String?): Intent =
    putExtra(SOURCE_ID, id).putExtra(SOURCE_STAMP, stamp)

internal fun Intent.withSource(server: MediaServer): Intent {
    val app = LumyApp.instance
    val id = app.artworkServerId(server) ?: return this
    val stamp = sourceStamps[server]
    if (stamp == null && app.currentEntry?.id == id) return this
    return attachSource(id, stamp)
}
