package com.hesier.lumy.ui.search

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.widget.EditText
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.RecyclerView
import com.hesier.lumy.LumyApp
import com.hesier.lumy.MediaSourceSession
import com.hesier.lumy.R
import com.hesier.lumy.core.ServerKind
import com.hesier.lumy.core.ServerSession
import com.hesier.lumy.data.SavedServer
import com.hesier.lumy.data.SessionStore
import com.hesier.lumy.ui.detail.DetailActivity
import com.hesier.lumy.ui.home.HomeActivity
import com.hesier.lumy.ui.player.PlayerActivity
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** Only the instrumentation package's own accounts receive the test query. */
internal class FusionSearchTest(private val test: Instrumentation) {
    private val app = LumyApp.instance
    private val store = SessionStore(test.context)
    private val windows = mutableListOf<Activity>()
    private lateinit var home: HomeActivity
    private lateinit var fixture: SearchEndpoint

    fun runAll(): String {
        val field = LumyApp::class.java.getDeclaredField("store").apply { isAccessible = true }
        val original = app.store
        val watch = app.settings.watchNextEnabled
        fixture = SearchEndpoint(test)
        try {
            main {
                app.settings.watchNextEnabled = false
                for (key in listOf("alpha", "beta")) {
                    val session = ServerSession(ServerKind.EMBY, "shared", "NAS", fixture.url, key, userId = key)
                    store.remove(key)
                    store.add(SavedServer(key, session, userName = key))
                }
                store.currentId = "alpha"
                field.set(app, store)
                app.settings.setSearchScope("alpha", null)
            }
            openSearch()
            retryAndSelect()
            verifyPlayback()
            verifySubmittedFocus()
            verifyDelayedResults()
            verifyStatusPanel()
            verifySourceJump()
            PlexSearchUnlockTest(test, home, fixture).runAll()
            verifyInvalidation()
            main { verifyPlexRefresh(store) }
            verifyPlexStream(test, store, fixture)
        } finally {
            main {
                windows.reversed().forEach { it.finish() }
                if (::home.isInitialized) home.finishAndRemoveTask()
                store.remove("locked")
                field.set(app, original)
                app.settings.setSearchScope("alpha", null)
                app.settings.watchNextEnabled = watch
                for (key in listOf("alpha", "beta")) {
                    app.sourceSessions.remove(key)
                    store.remove(key)
                }
            }
            fixture.close()
        }
        return "Fusion search isolation, retry, same IDs, pagination, detail, playback, return and invalidation passed"
    }

    private fun openSearch() {
        test.setInTouchMode(false)
        home = test.startActivitySync(Intent(test.targetContext, HomeActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)) as HomeActivity
        main { home.supportFragmentManager.beginTransaction().replace(R.id.content, SearchFragment()).commitNow() }
        await("query") { home.findViewById<EditText>(R.id.query).hasFocus() }
        main { home.findViewById<EditText>(R.id.query).setText("fixture") }
        await("current only") { card(0)?.text == "alpha" }
        check(fixture.paths.none { it.contains("UserId=beta") })
        val query = main { home.findViewById<EditText>(R.id.query) }
        if (main { ViewCompat.getRootWindowInsets(query)?.isVisible(WindowInsetsCompat.Type.ime()) == true }) {
            key(KeyEvent.KEYCODE_BACK)
        }
        main { query.setSelection(query.length()) }
        key(KeyEvent.KEYCODE_DPAD_RIGHT)
        await("scope button") { home.findViewById<View>(R.id.searchScopeButton).hasFocus() }
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        key(KeyEvent.KEYCODE_DPAD_DOWN)
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        await("partial results") { fixture.failed && card(0)?.text == "alpha" }
    }

    private fun retryAndSelect() {
        val before = fixture.paths.count { it.contains("UserId=alpha") }
        await("status") { home.findViewById<View>(R.id.searchStatus).isShown }
        key(KeyEvent.KEYCODE_DPAD_DOWN)
        await("status focus") { home.findViewById<View>(R.id.searchStatus).hasFocus() }
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        key(KeyEvent.KEYCODE_DPAD_DOWN)
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        await("retry second source") { card(1)?.text == "beta" }
        check(before == fixture.paths.count { it.contains("UserId=alpha") })
        key(KeyEvent.KEYCODE_DPAD_DOWN)
        await("first card") { card(0)?.parentCardFocused() == true }
        key(KeyEvent.KEYCODE_DPAD_DOWN)
        await("second card") { card(1)?.parentCardFocused() == true }
        key(KeyEvent.KEYCODE_DPAD_RIGHT)
        val grid = open(SearchResultsActivity::class.java)
        await("full page") { grid.findViewById<RecyclerView>(R.id.grid).hasFocus() }
        check(fixture.paths.any { "Limit=60" in it && "UserId=beta" in it })
    }

    private fun verifyPlayback() {
        val details = open(DetailActivity::class.java)
        await("detail") { details.findViewById<TextView>(R.id.title)?.text == "beta" }
        check(store.currentId == "alpha")
        val player = open(PlayerActivity::class.java)
        await("stream") { fixture.paths.any { "/Videos/" in it } }
        check(fixture.paths.any { "/Users/beta/Items/shared-item" in it })
        check(fixture.paths.none { "/Users/alpha/Items/shared-item" in it })
        check(store.currentId == "alpha")
        main { player.finish() }
        await("report") { fixture.stopped }
        await("detail return") { details.hasWindowFocus() }
        key(KeyEvent.KEYCODE_BACK)
        key(KeyEvent.KEYCODE_BACK)
        await("back to preview") { home.hasWindowFocus() && store.currentId == "alpha" }
        key(KeyEvent.KEYCODE_DPAD_LEFT)
        await("row restored") { card(1)?.parentCardFocused() == true }
    }

    private fun verifySubmittedFocus() {
        fun submit() {
            main {
                val query = home.findViewById<EditText>(R.id.query)
                query.requestFocus()
                query.setText("delayed")
                query.onEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH)
            }
            await("auto focus fast result") { card(0)?.text == "beta" && card(0)?.parentCardFocused() == true }
        }
        submit()
        await("auto focus first sorted result") { card(0)?.text == "alpha" && card(0)?.parentCardFocused() == true }
        submit()
        key(KeyEvent.KEYCODE_DPAD_RIGHT)
        key(KeyEvent.KEYCODE_DPAD_LEFT)
        await("manual navigation stops auto focus") {
            card(1)?.text == "beta" && card(1)?.parentCardFocused() == true
        }
    }

    private fun verifyDelayedResults() {
        main {
            val query = home.findViewById<EditText>(R.id.query)
            query.requestFocus()
            query.setText("delayed")
        }
        await("fast result first") { card(0)?.text == "beta" }
        main { check((card(0)?.parent as View).requestFocus()) }
        await("late insertion preserves focus") {
            card(1)?.text == "beta" && card(1)?.parentCardFocused() == true
        }
        key(KeyEvent.KEYCODE_DPAD_UP)
        await("inserted row") { card(0)?.text == "alpha" && card(0)?.parentCardFocused() == true }
        main {
            val query = home.findViewById<EditText>(R.id.query)
            query.requestFocus()
            query.setText("expired")
        }
        await("one account expired") {
            card(0)?.text == "alpha" && home.findViewById<TextView>(R.id.searchStatus).text ==
                home.getString(R.string.search_status_error, 2, 2, 1)
        }
    }

    private fun verifyStatusPanel() {
        val status = main { home.findViewById<View>(R.id.searchStatus) }
        main { home.findViewById<EditText>(R.id.query).setText("delayed") }
        await("status query") { status.isShown && card(0)?.text == "beta" }
        main { status.performClick() }
        val panel = main {
            val fragment = home.supportFragmentManager.findFragmentById(R.id.content)!!
            val sources = SearchFragment::class.java.getDeclaredField("sources").apply { isAccessible = true }.get(fragment)
            SearchSources::class.java.getDeclaredField("statusPanel").apply { isAccessible = true }.get(sources) as android.app.Dialog
        }
        fun statusText() = panel.findViewById<RecyclerView>(R.id.list)?.findViewHolderForAdapterPosition(0)
            ?.itemView?.findViewById<TextView>(R.id.detail)?.text
        await("pending status") { statusText() == home.getString(R.string.search_pending) }
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        await("live status") { panel.isShowing && statusText() == home.getString(R.string.search_has_results) }
        key(KeyEvent.KEYCODE_DPAD_DOWN)
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        await("jump to second source") { !panel.isShowing && card(1)?.parentCardFocused() == true }
    }

    private fun verifySourceJump() {
        val status = main { home.findViewById<View>(R.id.searchStatus) }
        fun open(query: String) {
            main { home.findViewById<EditText>(R.id.query).setText(query) }
            await("source ready") { status.isShown && card(0)?.text == "beta" }
            main { status.requestFocus() }
            key(KeyEvent.KEYCODE_DPAD_CENTER)
        }
        fun jump() {
            key(KeyEvent.KEYCODE_DPAD_DOWN)
            key(KeyEvent.KEYCODE_DPAD_CENTER)
        }
        open("delayedJump")
        jump()
        await("early jump") { card(0)?.text == "beta" && card(0)?.parentCardFocused() == true }
        await("jump survives insertion") { card(1)?.text == "beta" && card(1)?.parentCardFocused() == true }
        open("emptyFirst")
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        check(main { !home.hasWindowFocus() })
        jump()
        await("skip empty source") { card(0)?.parentCardFocused() == true }
        key(KeyEvent.KEYCODE_DPAD_RIGHT)
        await("second item") { card(0, 1)?.parentCardFocused() == true }
        val count = fixture.paths.count { "SearchTerm=emptyFirst" in it }
        main { status.requestFocus() }
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        jump()
        await("jump resets column") { card(0)?.parentCardFocused() == true }
        key(KeyEvent.KEYCODE_DPAD_UP)
        await("top row up focuses status") { status.isFocused }
        key(KeyEvent.KEYCODE_DPAD_UP)
        await("status up focuses query") { home.findViewById<View>(R.id.query).isFocused }
        check(store.currentId == "alpha" && count == fixture.paths.count { "SearchTerm=emptyFirst" in it })
    }

    private fun verifyInvalidation() = main {
        val entry = store.servers.last()
        val source = checkNotNull(MediaSourceSession.forEntry(entry))
        check(source.isValid())
        val locked = entry.copy(id = "locked", session = entry.session.copy(kind = ServerKind.PLEX), accountToken = "test")
        store.add(locked)
        check(MediaSourceSession.forEntry(locked) == null)
        store.remove(locked.id)
        store.update(entry.copy(session = entry.session.copy(userId = "replacement")))
        check(!source.isValid())
        check(MediaSourceSession.forEntry(entry) == null)
        check(store.currentId == "alpha")
    }

    private fun card(row: Int, column: Int = 0) = home.findViewById<RecyclerView>(R.id.rows)
        .findViewHolderForAdapterPosition(row)?.itemView?.findViewById<RecyclerView>(R.id.items)
        ?.findViewHolderForAdapterPosition(column)?.itemView?.findViewById<TextView>(R.id.title)

    private fun View.parentCardFocused(): Boolean = (parent as View).isFocused

    private fun <T : Activity> open(type: Class<T>): T {
        val monitor = test.addMonitor(type.name, null, false)
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        val screen = test.waitForMonitorWithTimeout(monitor, 5000)
        test.removeMonitor(monitor)
        checkNotNull(screen) { "Missing ${type.simpleName}" }
        windows.add(screen)
        return type.cast(screen)!!
    }

    private fun key(code: Int) {
        test.sendKeyDownUpSync(code)
        test.waitForIdleSync()
        SystemClock.sleep(250)
    }

    private fun await(label: String, ready: () -> Boolean) {
        val until = SystemClock.uptimeMillis() + 7000
        while (!main(ready)) {
            check(SystemClock.uptimeMillis() < until) {
                main { "Timeout: $label, rows=" + (0..1).map { card(it)?.let { c -> c.text to c.parentCardFocused() } } }
            }
            SystemClock.sleep(60)
        }
    }

    private fun <T> main(action: () -> T): T {
        var result: Result<T>? = null
        test.runOnMainSync { result = runCatching(action) }
        return checkNotNull(result).getOrThrow()
    }
}

internal class SearchEndpoint(test: Instrumentation) {
    private val socket = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    val url = "http://127.0.0.1:${socket.localPort}"
    private val video = test.context.assets.open("watch-next/fixture.mp4").use { it.readBytes() }
    val paths = CopyOnWriteArrayList<String>()
    @Volatile var failed = false
    @Volatile var stopped = false
    @Volatile var refreshedStream = false
    val releaseMetadata = java.util.concurrent.CountDownLatch(1)

    init {
        thread(isDaemon = true) {
            while (!socket.isClosed) runCatching {
                val client = socket.accept()
                thread(isDaemon = true) { runCatching { client.use(::respond) } }
            }
        }
    }

    fun close() = socket.close()

    private fun respond(client: Socket) {
        val input = client.getInputStream().bufferedReader()
        val path = input.readLine()?.split(' ')?.getOrNull(1) ?: return
        val headers = generateSequence { input.readLine() }.takeWhile { it.isNotEmpty() }.toList()
        val user = headers.firstOrNull { it.startsWith("X-Emby-Token:", true) }?.substringAfter(':')?.trim()
        paths.add(path)
        if ("SearchTerm=delayed" in path && "IncludeItemTypes=Movie" in path && user == "alpha") {
            Thread.sleep(1300)
        }
        val stream = "/Videos/" in path || "/fixture.mp4" in path
        if ("/fixture.mp4" in path) refreshedStream = headers.any { it.equals("X-Plex-Token: new", true) }
        if ("/library/metadata/1" in path) releaseMetadata.await(5, java.util.concurrent.TimeUnit.SECONDS)
        val fail = user == "beta" && "SearchTerm" in path && !failed
        if (fail) failed = true
        if ("Playing/Stopped" in path && user == "beta") stopped = true
        val movie = """{"Id":"shared-item","Type":"Movie","Name":"$user","MediaSources":[{"Id":"v","Container":"mp4"}]}"""
        val body = when {
            stream -> video
            "/hubs/search" in path -> PLEX_RESULTS.toByteArray()
            "/library/metadata/1" in path -> PLEX_DETAIL.toByteArray()
            "/System/Info" in path -> """{"Id":"shared"}""".toByteArray()
            "/Items/shared-item" in path -> movie.toByteArray()
            "SearchTerm=emptyFirst" in path && user == "alpha" -> """{"Items":[]}""".toByteArray()
            "SearchTerm=emptyFirst" in path && "IncludeItemTypes=Movie" in path ->
                """{"Items":[$movie,{"Id":"other","Type":"Movie","Name":"Other"}],"TotalRecordCount":2}""".toByteArray()
            "IncludeItemTypes=Movie" in path -> """{"Items":[$movie],"TotalRecordCount":1}""".toByteArray()
            else -> """{"Items":[]}""".toByteArray()
        }
        val type = if (stream) "video/mp4" else "application/json"
        val status = when {
            fail -> "500 Error"
            "SearchTerm=expired" in path && user == "beta" -> "401 Unauthorized"
            else -> "200 OK"
        }
        client.getOutputStream().apply {
            write("HTTP/1.1 $status\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
            write(body)
            flush()
        }
    }
}
