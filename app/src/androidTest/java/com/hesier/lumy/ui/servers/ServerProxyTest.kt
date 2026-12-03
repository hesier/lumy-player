package com.hesier.lumy.ui.servers

import android.app.Instrumentation
import android.content.Intent
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.EditText
import android.widget.TextView
import com.hesier.lumy.LumyApp
import com.hesier.lumy.R
import com.hesier.lumy.core.ServerKind
import com.hesier.lumy.core.ServerSession
import com.hesier.lumy.data.SavedServer
import com.hesier.lumy.data.ServerProxy
import com.hesier.lumy.net.HttpProxyAddress
import com.hesier.lumy.net.NetworkProxyConfig
import com.hesier.lumy.net.ProxyLogin
import com.hesier.lumy.net.ProxyType
import com.hesier.lumy.ui.home.HomeActivity
import com.hesier.lumy.ui.login.DirectLoginActivity
import com.hesier.lumy.ui.login.LoginActivity
import com.hesier.lumy.ui.login.ServerProxyDraft
import com.hesier.lumy.ui.settings.NetworkProxyForm
import com.hesier.lumy.ui.settings.SettingsActivity
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

class ServerProxyTest(private val instrumentation: Instrumentation) {
    private val app get() = LumyApp.instance

    fun runAll(): String {
        val prefs = instrumentation.targetContext.getSharedPreferences("settings", 0)
        val recentKeys = listOf("recent_server_proxy_address", "recent_server_proxy_type")
        val originalRecent = recentKeys.associateWith { prefs.getString(it, null) }
        val originalServer = app.store.currentId
        val originalDraft = app.serverProxyDraft
        val originalIds = app.store.servers.map { it.id }.toSet()
        Endpoint("origin").use { origin ->
            Endpoint("custom").use { custom ->
                try {
                    verifySavedRoutes(origin, custom)
                    verifyPlexPinReload(custom)
                    val saved = verifyLogin(custom, originalIds)
                    verifyHomeRecovery(saved, custom)
                } finally {
                    main {
                        app.store.servers.filter { it.id !in originalIds }.forEach { app.removeServer(it.id) }
                        app.store.currentId = originalServer
                        app.serverProxyDraft = originalDraft
                        check(prefs.edit().apply {
                            originalRecent.forEach { (key, value) -> putString(key, value) }
                        }.commit())
                        check(instrumentation.targetContext.getSharedPreferences("session", 0).edit().commit())
                    }
                }
            }
        }
        return "Server proxy: login-page setup, Plex PIN reload, saved routing, recent protocol, keyboard save, and home recovery verified"
    }

    private fun verifySavedRoutes(origin: Endpoint, custom: Endpoint) {
        val id = UUID.randomUUID().toString()
        try {
            val request = Request.Builder().url("http://127.0.0.1:${origin.port}/route").build()
            check(app.serverNetwork(id) == null)
            check(body(app.plex.http, request) == "origin")
            main { app.setServerProxy(id, ServerProxy(enabled = true, config = custom.config)) }
            check(body(checkNotNull(app.serverNetwork(id)).http, request) == "custom")
            check(app.settings.recentServerProxy?.address?.port == custom.port)
            main { app.setServerProxy(id, ServerProxy(config = custom.config)) }
            check(app.serverNetwork(id) == null)
            check(app.settings.serverProxy(id).config?.address?.port == custom.port)
            check(body(app.plex.http, request) == "origin")
            val session = ServerSession(ServerKind.JELLYFIN, "test-server", "Direct fixture",
                "http://127.0.0.1:${origin.port}", "test-session", userId = "test-user")
            val requestsBefore = origin.requests.size
            check(!runBlocking { app.testServerProxy(SavedServer(id, session), app.settings.serverProxy(id)) })
            check(origin.requests.size == requestsBefore)
            main {
                val https = NetworkProxyConfig(ProxyType.HTTPS, custom.config.address)
                app.setServerProxy(id, ServerProxy(enabled = true, config = https))
            }
            check(app.settings.recentServerProxy?.type == ProxyType.HTTPS)
        } finally {
            main { app.setServerProxy(id, ServerProxy()) }
        }
    }

    private fun verifyPlexPinReload(proxy: Endpoint) {
        val policy = ServerProxy(enabled = true, config = proxy.config)
        val draft = ServerProxyDraft(policy, app.createServerNetwork(policy))
        main { app.serverProxyDraft = draft }
        val intent = draft.attach(LoginActivity.intent(instrumentation.targetContext)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        instrumentation.setInTouchMode(false)
        val activity = instrumentation.startActivitySync(intent) as LoginActivity
        try {
            await("initial Plex PIN proxy request") { proxy.requests.any(::isPlexConnect) }
            await("initial Plex PIN failure") { activity.findViewById<View>(R.id.code_progress).visibility == View.GONE }
            val previous = proxy.requests.count(::isPlexConnect)
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)
            main { check(activity.findViewById<View>(R.id.proxy).isFocused) }
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
            check(dialogNode("save").performAction(AccessibilityNodeInfo.ACTION_CLICK))
            await("Plex PIN proxy request after saving") { proxy.requests.count(::isPlexConnect) > previous }
        } finally {
            main { activity.finish() }
            instrumentation.waitForIdleSync()
        }
    }

    private fun isPlexConnect(request: String): Boolean = request.startsWith("CONNECT plex.tv:443 ")

    private fun verifyLogin(proxy: Endpoint, originalIds: Set<String>): SavedServer {
        val intent = DirectLoginActivity.intent(instrumentation.targetContext, ServerKind.JELLYFIN)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        instrumentation.setInTouchMode(false)
        val activity = instrumentation.startActivitySync(intent) as DirectLoginActivity
        instrumentation.waitForIdleSync()
        verifyKeyboardSave(activity, proxy)
        main {
            activity.findViewById<EditText>(R.id.address).setText("http://media-proxy-test.invalid:8096")
            activity.findViewById<EditText>(R.id.username).setText("test-user")
            activity.findViewById<EditText>(R.id.password).setText("test-password")
            check(activity.findViewById<View>(R.id.connect).requestFocus())
        }
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)
        main { check(activity.findViewById<View>(R.id.proxy).isFocused) }
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
        await("proxy dialog has focus") { visibleNode("proxy_enabled")?.isFocused == true }
        check(visibleNode("host") == null)
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN)
        await("save has focus with proxy disabled") { visibleNode("save")?.isFocused == true }
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_UP)
        check(dialogNode("proxy_enabled").isFocused)
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN)
        check(dialogNode("protocol_https").isChecked && dialogNode("protocol_https").isFocused)
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_LEFT)
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
        check(dialogNode("protocol_http").isChecked)
        check(dialogNode("host").text.toString() == "127.0.0.1")
        check(dialogNode("port").text.toString() == proxy.port.toString())
        check(dialogNode("save").performAction(AccessibilityNodeInfo.ACTION_CLICK))
        instrumentation.waitForIdleSync()
        main { check(activity.findViewById<View>(R.id.connect).requestFocus()) }
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
        val deadline = SystemClock.uptimeMillis() + 8_000
        while (SystemClock.uptimeMillis() < deadline && app.currentEntry?.id?.let { it !in originalIds } != true) {
            SystemClock.sleep(50)
        }
        val saved = checkNotNull(app.store.servers.singleOrNull { it.id !in originalIds }) {
            "Login did not save a server. Proxy requests: ${proxy.requests}; " +
                "status: ${activity.findViewById<TextView>(R.id.status).text}"
        }
        check(saved.session.token == "test-session")
        check(runBlocking { app.currentServer()?.isReachable() } == true)
        val playback = Request.Builder().url("${saved.session.baseUrl}/route").build()
        check(body(app.serverHttp(saved), playback) == "custom")
        check(app.settings.serverProxy(saved.id).activeConfig?.address?.port == proxy.port)
        check(runBlocking { app.testServerProxy(saved, app.settings.serverProxy(saved.id)) })
        check(proxy.requests.any { it.startsWith("GET http://media-proxy-test.invalid:8096/System/Info/Public ") })
        check(proxy.requests.any { it.startsWith("POST http://media-proxy-test.invalid:8096/Users/AuthenticateByName ") })
        return saved
    }

    private fun verifyKeyboardSave(activity: DirectLoginActivity, proxy: Endpoint) {
        main {
            val login = checkNotNull(ProxyLogin.create(ProxyType.HTTP, "proxy-user", "proxy-password"))
            val policy = ServerProxy(true, NetworkProxyConfig(ProxyType.HTTP, proxy.config.address, login))
            var saved: ServerProxy? = null
            val form = NetworkProxyForm(activity, policy) { saved = it }
            form.show()
            form.findViewById<EditText>(R.id.password).onEditorAction(EditorInfo.IME_ACTION_DONE)
            check(saved?.activeConfig?.username == "proxy-user")
            check(!form.isShowing)
        }
    }

    private fun verifyHomeRecovery(saved: SavedServer, proxy: Endpoint) {
        main { app.setServerProxy(saved.id, ServerProxy(config = proxy.config)) }
        val intent = Intent(instrumentation.targetContext, HomeActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        val home = instrumentation.startActivitySync(intent) as HomeActivity
        await("home load error") {
            home.hasWindowFocus() && visibleNode("action")?.text?.toString() == home.getString(R.string.reconnect)
        }
        val settings = openSavedProxy(home, saved)
        check(visibleNode("test_connection") == null)
        check(visibleNode("host") == null)
        check(dialogNode("proxy_enabled").performAction(AccessibilityNodeInfo.ACTION_CLICK))
        check(dialogNode("test_connection").isVisibleToUser)
        val before = proxy.requests.count { "/UserViews?" in it }
        check(dialogNode("save").performAction(AccessibilityNodeInfo.ACTION_CLICK))
        await("proxy saved") { app.settings.serverProxy(saved.id).activeConfig != null }
        await("settings regains focus after saving") { settings.hasWindowFocus() }
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        await("back leaves the settings list") {
            settings.isFinishing || settings.findViewById<View>(R.id.categories).hasFocus()
        }
        if (!settings.isFinishing) instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        await("home reloaded its media through the proxy") {
            proxy.requests.count { "/UserViews?" in it } > before && nodeWithText("Recovered media") != null
        }
        check(visibleNode("action") == null)
    }

    private fun openSavedProxy(home: HomeActivity, saved: SavedServer): SettingsActivity {
        val monitor = instrumentation.addMonitor(SettingsActivity::class.java.name, null, false)
        main { check(home.findViewById<ViewGroup>(R.id.sidebar_footer).getChildAt(0).performClick()) }
        val settings = checkNotNull(instrumentation.waitForMonitorWithTimeout(monitor, 5_000)) as SettingsActivity
        await("settings visible") { settings.hasWindowFocus() }
        repeat(6) { instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN) }
        await("saved server visible") { nodeWithText(saved.displayName) != null }
        clickRow(saved.displayName)
        val label = settings.getString(R.string.proxy_status_off)
        await("server proxy entry") { nodeWithText(label) != null }
        clickRow(label)
        dialogNode("proxy_enabled")
        return settings
    }

    private fun nodeWithText(text: String): AccessibilityNodeInfo? =
        instrumentation.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText(text)
            ?.firstOrNull { it.text?.toString() == text && it.isVisibleToUser }

    private fun clickRow(text: String) {
        var node = checkNotNull(nodeWithText(text))
        while (!node.isClickable) node = checkNotNull(node.parent)
        check(node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private fun await(description: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 5_000
        while (SystemClock.uptimeMillis() < deadline) {
            if (condition()) return
            SystemClock.sleep(50)
        }
        error("Timed out: $description")
    }

    private fun visibleNode(id: String): AccessibilityNodeInfo? {
        val qualified = "${instrumentation.targetContext.packageName}:id/$id"
        return instrumentation.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByViewId(qualified)
            ?.firstOrNull { it.isVisibleToUser }
    }

    private fun dialogNode(id: String): AccessibilityNodeInfo {
        await("proxy dialog control $id") { visibleNode(id) != null }
        return checkNotNull(visibleNode(id))
    }

    private fun main(action: () -> Unit) {
        var outcome: Result<Unit>? = null
        instrumentation.runOnMainSync { outcome = runCatching(action) }
        checkNotNull(outcome).getOrThrow()
    }

    private fun body(client: OkHttpClient, request: Request): String =
        client.newBuilder().callTimeout(3, TimeUnit.SECONDS).build()
            .newCall(request).execute().use { checkNotNull(it.body).string() }

    private class Endpoint(private val label: String) : AutoCloseable {
        private val listener = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val requests = CopyOnWriteArrayList<String>()
        val port: Int get() = listener.localPort
        val config get() = NetworkProxyConfig(ProxyType.HTTP, checkNotNull(HttpProxyAddress.of("127.0.0.1", port)))

        init {
            Thread {
                while (!listener.isClosed) {
                    runCatching {
                        listener.accept().use { socket ->
                            socket.soTimeout = 2000
                            val reader = socket.getInputStream().bufferedReader()
                            val request = reader.readLine() ?: return@use
                            requests += request
                            val headers = generateSequence(reader::readLine).takeWhile(String::isNotEmpty).toList()
                            val length = headers.firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
                                ?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
                            repeat(length) { reader.read() }
                            val body = when {
                                "/System/Info/Public" in request ->
                                    """{"Id":"test-server","ServerName":"Proxy verification","ProductName":"Jellyfin Server"}"""
                                "/Users/AuthenticateByName" in request ->
                                    """{"AccessToken":"test-session","User":{"Id":"test-user"},"ServerId":"test-server"}"""
                                "/Items?UserId=test-user" in request ->
                                    """{"Items":[{"Id":"test-media","Name":"Recovered media","Type":"Movie"}]}"""
                                "/route" in request -> label
                                else -> """{"Items":[]}"""
                            }
                            val status = if (request.startsWith("CONNECT ")) "403 Forbidden" else "200 OK"
                            val header = "HTTP/1.1 $status\r\nContent-Type: application/json\r\n" +
                                "Content-Length: ${body.length}\r\nConnection: close\r\n\r\n"
                            socket.getOutputStream().write((header + body).toByteArray())
                        }
                    }
                }
            }.apply { isDaemon = true; start() }
        }

        override fun close() = listener.close()
    }
}
