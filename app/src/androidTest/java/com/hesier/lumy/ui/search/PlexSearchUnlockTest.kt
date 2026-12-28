package com.hesier.lumy.ui.search

import android.app.Dialog
import android.app.Instrumentation
import android.os.SystemClock
import android.view.KeyEvent
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.hesier.lumy.R
import com.hesier.lumy.LumyApp
import com.hesier.lumy.MediaSourceSession
import com.hesier.lumy.core.ServerKind
import com.hesier.lumy.core.ServerSession
import com.hesier.lumy.data.PlexHomeIdentity
import com.hesier.lumy.data.SavedServer
import com.hesier.lumy.databinding.FragmentSearchBinding
import com.hesier.lumy.plex.PlexAccount
import com.hesier.lumy.plex.PlexClient
import com.hesier.lumy.ui.home.HomeActivity
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

internal const val PLEX_RESULTS = """{"MediaContainer":{"Hub":[{"hubIdentifier":"movie","type":"movie",
    "Metadata":[{"ratingKey":"a","title":"Plex result","type":"movie","librarySectionID":1}]}]}}"""

internal class PlexSearchUnlockTest(
    private val test: Instrumentation,
    private val home: HomeActivity,
    private val fixture: SearchEndpoint,
) {
    private val app = LumyApp.instance
    private val store = app.store
    private val member = PlexHomeIdentity("fixture-root", "12", "Adult")
    private val entry = SavedServer("plex-search", ServerSession(ServerKind.PLEX, "fixture", "Plex", fixture.url, "media"),
        accountToken = "fixture-member", plexHome = member)
    private lateinit var search: SearchCoordinator
    private lateinit var controls: SearchSources
    @Volatile private var attempts = 0

    fun runAll() {
        val auto = app.settings.plexHomeAutoSignIn
        try {
            main {
                store.remove(entry.id)
                store.add(entry)
                app.settings.plexHomeAutoSignIn = false
                app.lockPlexHome()
                controls = SearchSources(FragmentSearchBinding.inflate(home.layoutInflater), home.lifecycleScope)
                search = SearchCoordinator(home.lifecycleScope, listOf(checkNotNull(app.currentEntry), entry), "unlock") {}
                search.start()
            }
            await("locked source") { search.slots.last().canUnlock && !search.slots.first().pending }
            val before = fixture.paths.count { "SearchTerm=unlock" in it }
            openPin()
            key(KeyEvent.KEYCODE_BACK)
            await("cancel") { home.hasWindowFocus() && app.needsSearchUnlock(entry) }
            openPin()
            repeat(4) { key(KeyEvent.KEYCODE_0) }
            await("invalid PIN") { attempts == 1 && app.needsSearchUnlock(entry) &&
                pin()?.findViewById<android.widget.TextView>(R.id.status)?.text == home.getString(R.string.plex_home_pin_invalid) }
            check(fixture.paths.none { "/hubs/search" in it })
            repeat(4) { key(KeyEvent.KEYCODE_1) }
            await("unlocked Plex results") { search.slots.last().rows.singleOrNull()?.items?.firstOrNull()?.id == "a" }
            check(before == fixture.paths.count { "SearchTerm=unlock" in it })
            main { checkSession() }
        } finally {
            main {
                if (::controls.isInitialized) controls.close()
                if (::search.isInitialized) search.cancel()
                app.lockPlexHome()
                app.settings.plexHomeAutoSignIn = auto
                store.currentId = "alpha"
                app.sourceSessions.remove(entry.id)
                store.remove(entry.id)
            }
        }
    }

    private fun checkSession() {
        check(store.currentId == "alpha" && app.needsPlexHomeSelection(entry))
        val source = checkNotNull(MediaSourceSession.forEntry(entry))
        app.switchTo("beta")
        app.switchTo("alpha")
        check(source.isValid())
        val changed = entry.copy(plexHome = member.copy(userId = "13"))
        store.update(changed)
        check(!source.isValid() && !app.unlockSearchMember(entry) && app.needsSearchUnlock(changed))
        store.update(entry)
        app.lockPlexHome()
        check(!source.isValid())
        app.settings.plexHomeAutoSignIn = true
        check(app.needsPlexHomeSelection(entry) && MediaSourceSession.forEntry(entry) != null)
    }

    private fun openPin() {
        main { controls.showStatus(search, onJump = { error("Locked source") }) { account } }
        val status = main { controls.field("statusPanel") as Dialog }
        fun focused(index: Int) = status.findViewById<RecyclerView>(R.id.list)
            ?.findViewHolderForAdapterPosition(index)?.itemView?.let { it.hasWindowFocus() && it.hasFocus() } == true
        await("status focus") { focused(0) }
        key(KeyEvent.KEYCODE_DPAD_DOWN)
        await("locked row") { focused(1) }
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        await("PIN dialog") { pin()?.currentFocus?.hasWindowFocus() == true }
    }

    private fun Any.field(name: String): Any? =
        javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)

    private fun pin() = controls.field("unlock")?.field("panel") as? Dialog

    private val account by lazy {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            check(request.header("X-Plex-Token") == member.accountToken)
            var code = 200
            val xml = when (request.url.encodedPath) {
                "/api/home/users" -> """<MediaContainer><User id="12" title="Adult" protected="1"/></MediaContainer>"""
                "/api/home/users/12/switch" -> {
                    attempts++
                    if (request.url.queryParameter("pin") != "1111") code = 401
                    """<user authenticationToken="fixture-member"/>"""
                }
                else -> error("Unexpected Plex path")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("Fixture")
                .body(xml.toResponseBody()).build()
        }.build()
        PlexAccount(PlexClient(app.plex.info, http))
    }

    private fun key(code: Int) {
        test.sendKeyDownUpSync(code)
        test.waitForIdleSync()
        SystemClock.sleep(120)
    }

    private fun await(label: String, ready: () -> Boolean) {
        val until = SystemClock.uptimeMillis() + 5000
        while (!main(ready)) {
            check(SystemClock.uptimeMillis() < until) { "Timeout: $label" }
            SystemClock.sleep(50)
        }
    }

    private fun <T> main(action: () -> T): T {
        var result: Result<T>? = null
        test.runOnMainSync { result = runCatching(action) }
        return checkNotNull(result).getOrThrow()
    }
}
