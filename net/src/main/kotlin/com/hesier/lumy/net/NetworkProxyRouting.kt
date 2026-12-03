package com.hesier.lumy.net

import okhttp3.ConnectionPool
import okhttp3.Credentials
import okhttp3.Dns
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.InetSocketAddress
import java.net.InetAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.Socket
import java.net.URI
import java.security.MessageDigest
import java.util.Collections
import java.util.UUID
import java.util.WeakHashMap

enum class ProxyType { HTTP, HTTPS, SOCKS5 }

class HttpProxyAddress private constructor(val host: String, val port: Int) {
    val authority: String get() = if (':' in host) "[$host]:$port" else "$host:$port"

    companion object {
        fun of(host: String, port: Int): HttpProxyAddress? {
            val name = host.trim().removeSurrounding("[", "]")
            return parse(if (':' in name) "[$name]:$port" else "$name:$port")
        }

        fun parse(input: String): HttpProxyAddress? {
            val uri = try {
                URI("http://${input.trim()}")
            } catch (_: java.net.URISyntaxException) {
                return null
            }
            val host = uri.host ?: return null
            if (uri.rawAuthority != "$host:${uri.port}" || uri.port !in 1..65535 ||
                uri.rawPath.isNotEmpty() || uri.rawQuery != null || uri.rawFragment != null
            ) return null
            return HttpProxyAddress(host.removeSurrounding("[", "]"), uri.port)
        }
    }
}

// Keep credentials out of data-class string representations and route diagnostics.
class ProxyLogin private constructor(internal val username: String, internal val password: String) {
    companion object {
        fun create(type: ProxyType, username: String, password: String): ProxyLogin? {
            val valid = when (type) {
                ProxyType.HTTP, ProxyType.HTTPS -> ':' !in username && (username + password).none(Char::isISOControl)
                ProxyType.SOCKS5 -> listOf(username, password).all { value ->
                    value.toByteArray(Charsets.UTF_8).size in 1..255 && value.none(Char::isISOControl)
                }
            }
            return ProxyLogin(username, password).takeIf { valid && username.isNotEmpty() && password.isNotEmpty() }
        }
    }
}

class NetworkProxyConfig(val type: ProxyType, val address: HttpProxyAddress, val login: ProxyLogin? = null) {
    internal val route = if (type != ProxyType.SOCKS5) Proxy(
        Proxy.Type.HTTP, InetSocketAddress.createUnresolved(address.host, address.port),
    ) else Proxy.NO_PROXY
    internal val id = UUID.randomUUID().toString()
    val username: String? get() = login?.username
    val password: String? get() = login?.password
}

class NetworkProxyRouting(initial: NetworkProxyConfig?, private val system: ProxySelector? = ProxySelector.getDefault()) :
    ProxySelector() {
    @Volatile private var config = initial
    val activeConfig: NetworkProxyConfig? get() = config
    private val connections = ConnectionPool()
    private val tlsTunnels = Collections.synchronizedMap(WeakHashMap<Socket, NetworkProxyConfig>())
    private class CallRoute(val config: NetworkProxyConfig?)
    private val callRoute = ThreadLocal<CallRoute>()
    private val selectedConfig: NetworkProxyConfig?
        get() {
            val call = callRoute.get() ?: return config
            return call.config
        }

    fun update(value: NetworkProxyConfig?) {
        config = value
        connections.evictAll()
    }

    fun configure(builder: OkHttpClient.Builder): OkHttpClient.Builder {
        val original = builder.build()
        val originTrust = original.x509TrustManager
        val tlsFactory = originTrust?.let { original.sslSocketFactory }
        if (originTrust != null && tlsFactory != null) {
            builder.sslSocketFactory(ProxyTlsSocketFactory(tlsFactory) { socket, tunnel ->
                tlsTunnels[socket] = tunnel
            }, originTrust)
        }
        return builder.connectionPool(connections).proxySelector(this)
            .socketFactory(ProxySocketFactory(tlsFactory, proxyHostnameVerifier) { callRoute.get()?.config })
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    val socks = callRoute.get()?.config?.takeIf { it.type == ProxyType.SOCKS5 }
                    return if (socks == null) Dns.SYSTEM.lookup(hostname) else listOf(socksRouteAddress(hostname, socks))
                }
            }).proxyAuthenticator { route, response ->
            val selected = callRoute.get()?.config
            val login = selected?.login
            val basic = response.challenges().firstOrNull { it.scheme.equals("Basic", ignoreCase = true) }
            if (selected !== config || selected == null || selected.type == ProxyType.SOCKS5 || route?.proxy != selected.route ||
                login == null || basic == null || response.request.header("Proxy-Authorization") != null
            ) null else response.request.newBuilder().header(
                "Proxy-Authorization", Credentials.basic(login.username, login.password, basic.charset),
            ).build()
        }.addInterceptor { chain ->
            val previous = callRoute.get()
            callRoute.set(CallRoute(config))
            try {
                chain.proceed(chain.request())
            } finally {
                if (previous == null) callRoute.remove() else callRoute.set(previous)
            }
        }.addNetworkInterceptor { chain ->
            val connection = chain.connection()!!
            val selected = callRoute.get()?.config
            val socket = connection.socket()
            val tunnel = (socket as? ConfiguredProxySocket)?.config ?: tlsTunnels[socket]
            val expectedTunnel = selected?.takeIf { it.type != ProxyType.HTTP }
            // An active exchange can outlive eviction. Never send a new request over a different route.
            if (selected !== config || tunnel !== expectedTunnel ||
                connection.route().proxy !in select(chain.request().url.toUri())
            ) throw IOException("Network proxy route changed")
            chain.proceed(chain.request())
        }
    }

    // Carry the target hostname through OkHttp without a local DNS lookup.
    private fun socksRouteAddress(host: String, selected: NetworkProxyConfig): InetAddress {
        val hash = MessageDigest.getInstance("SHA-256").digest((selected.id + host).toByteArray())
        return InetAddress.getByAddress(host, hash.copyOf(16))
    }

    override fun select(uri: URI): List<Proxy> =
        selectedConfig?.route?.let(::listOf) ?: system?.select(uri).orEmpty().ifEmpty { listOf(Proxy.NO_PROXY) }

    override fun connectFailed(uri: URI, address: SocketAddress, error: IOException) {
        if (config == null) system?.connectFailed(uri, address, error)
    }

    private companion object {
        // Retain OkHttp's strict DNS and IP verification even if the origin client uses another verifier.
        val proxyHostnameVerifier by lazy { OkHttpClient().hostnameVerifier }
    }
}
