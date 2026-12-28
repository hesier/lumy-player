package com.hesier.lumy.ui.search

import android.app.Instrumentation
import android.content.Intent
import android.os.SystemClock
import com.hesier.lumy.ui.player.PlayerActivity
import com.hesier.lumy.LumyApp
import com.hesier.lumy.MediaSourceSession
import com.hesier.lumy.core.ServerKind
import com.hesier.lumy.core.ServerSession
import com.hesier.lumy.data.PlexHomeIdentity
import com.hesier.lumy.data.SavedServer
import com.hesier.lumy.data.SessionStore

internal fun verifyPlexRefresh(store: SessionStore) {
    val app = LumyApp.instance
    val initial = ServerSession(ServerKind.PLEX, "fixture", "Plex", "http://127.0.0.1:8001", "old")
    val member = PlexHomeIdentity("home", "one", "First")
    val entry = SavedServer("plex-refresh", initial, accountToken = "account", plexHome = member)
    val oldAuto = app.settings.plexHomeAutoSignIn
    try {
        app.settings.plexHomeAutoSignIn = true
        store.remove(entry.id)
        store.add(entry)
        val source = checkNotNull(MediaSourceSession.forEntry(entry))
        val intent = source.attach(Intent())
        val previous = source.server
        val updated = entry.copy(session = initial.copy(baseUrl = "http://127.0.0.1:8002", token = "new"))
        store.update(updated)
        check(source.matches(intent))
        check(source.server !== previous)
        check(source.server.playbackHeaders()["X-Plex-Token"] == "new")
        check(source.server.imageUrl("poster", 100, 100).startsWith(updated.session.baseUrl))
        check(MediaSourceSession.forEntry(entry) === source)
        store.update(updated.copy(plexHome = member.copy(userId = "two")))
        check(!source.matches(intent))
        check(MediaSourceSession.forEntry(entry) == null)
        store.update(updated.copy(accountToken = "replacement"))
        check(!source.isValid())
        store.remove(entry.id)
        check(!source.isValid())
    } finally {
        app.sourceSessions.remove(entry.id)
        store.remove(entry.id)
        app.settings.plexHomeAutoSignIn = oldAuto
    }
}

internal const val PLEX_DETAIL = """{"MediaContainer":{"Metadata":[{"ratingKey":"1","type":"movie","title":"Test",
    "Media":[{"id":1,"container":"mp4","Part":[{"id":2,"key":"/fixture.mp4","duration":600000}]}]}]}}"""

/** Rotate the token after player construction and inspect the actual Media3 request. */
internal fun verifyPlexStream(test: Instrumentation, store: SessionStore, fixture: SearchEndpoint) {
    val app = LumyApp.instance
    val initial = ServerSession(ServerKind.PLEX, "fixture", "Plex", fixture.url, "old")
    val entry = SavedServer("plex-stream", initial, accountToken = "account",
        plexHome = PlexHomeIdentity("home", "one", "First"))
    val auto = app.settings.plexHomeAutoSignIn
    var player: PlayerActivity? = null
    try {
        app.settings.plexHomeAutoSignIn = true
        store.remove(entry.id)
        store.add(entry)
        app.settings.setServerQualityOverride(entry.id, 0)
        val intent = PlayerActivity.intent(test.targetContext, "1", 0, 0).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        test.runOnMainSync { checkNotNull(MediaSourceSession.forEntry(entry)).attach(intent) }
        player = test.startActivitySync(intent) as PlayerActivity
        waitForRequest { fixture.paths.any { "/library/metadata/1" in it } }
        store.update(entry.copy(session = initial.copy(token = "new")))
        fixture.releaseMetadata.countDown()
        waitForRequest { fixture.refreshedStream }
        check(store.currentId == "alpha")
    } finally {
        fixture.releaseMetadata.countDown()
        test.runOnMainSync { player?.finish() }
        test.waitForIdleSync()
        app.settings.plexHomeAutoSignIn = auto
        app.settings.setServerQualityOverride(entry.id, null)
        app.sourceSessions.remove(entry.id)
        store.remove(entry.id)
    }
}

private fun waitForRequest(ready: () -> Boolean) {
    val until = SystemClock.uptimeMillis() + 7000
    while (!ready()) {
        check(SystemClock.uptimeMillis() < until) { "Missing expected Plex request" }
        SystemClock.sleep(50)
    }
}
