package com.hesier.lumy.net

import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.DataInputStream
import java.io.IOException
import java.net.Socket
import javax.net.ssl.SSLSocket
import java.net.ServerSocket
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

class NetworkProxyRoutingTest {
    @Test
    fun acceptsHostAndPortWithoutCredentials() {
        assertEquals("proxy.example:8080", HttpProxyAddress.parse(" proxy.example:8080 ")?.authority)
        assertEquals("[::1]:8080", HttpProxyAddress.parse("[::1]:8080")?.authority)
        listOf("proxy.example", "proxy.example:0", "proxy.example:65536", "http://proxy.example:80",
            "user@proxy.example:80", "proxy.example:80/path", "proxy.example:80?query",
            "proxy.example:80#fragment").forEach { assertNull(it, HttpProxyAddress.parse(it)) }
    }

    @Test
    fun existingAndDerivedClientsUseNewProxyAndCanDisableIt() {
        MockWebServer().use { origin ->
            MockWebServer().use { proxy ->
                origin.enqueue(MockResponse().setBody("direct"))
                origin.enqueue(MockResponse().setBody("direct again"))
                proxy.enqueue(MockResponse().setBody("proxied"))
                proxy.enqueue(MockResponse().setBody("derived"))
                val routing = NetworkProxyRouting(null, system = null)
                val client = routing.configure(OkHttpClient.Builder()).build()
                val derived = client.newBuilder().build()
                val request = Request.Builder().url(origin.url("/media")).build()

                assertEquals("direct", client.responseBody(request))
                routing.update(httpProxy(proxy.port))
                assertEquals("proxied", client.responseBody(request))
                assertEquals("derived", derived.responseBody(request))
                assertEquals("GET ${origin.url("/media")} HTTP/1.1", proxy.takeRequest().requestLine)
                assertEquals(1, origin.requestCount)
                routing.update(null)
                assertEquals("direct again", derived.responseBody(request))
            }
        }
    }

    @Test
    fun proxyFailureDoesNotFallBackToDirectAndHttpsUsesConnect() {
        MockWebServer().use { origin ->
            MockWebServer().use { proxy ->
                origin.enqueue(MockResponse().setBody("direct"))
                proxy.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
                proxy.enqueue(MockResponse().setResponseCode(403))
                val routing = NetworkProxyRouting(httpProxy(proxy.port), system = null)
                val client = routing.configure(OkHttpClient.Builder()).retryOnConnectionFailure(false).build()
                val http = Request.Builder().url(origin.url("/media")).build()
                val https = Request.Builder().url("https://media.invalid/library").build()

                assertThrows(IOException::class.java) { client.responseBody(http) }
                assertThrows(IOException::class.java) { client.responseBody(https) }
                proxy.takeRequest()
                assertEquals("CONNECT media.invalid:443 HTTP/1.1", proxy.takeRequest().requestLine)
                assertEquals(0, origin.requestCount)
            }
        }
    }

    @Test
    fun httpBasicCredentialsAreSentAfterAProxyChallenge() {
        MockWebServer().use { proxy ->
            proxy.enqueue(MockResponse().setResponseCode(407).addHeader("Proxy-Authenticate", "Basic realm=proxy"))
            proxy.enqueue(MockResponse().setBody("authenticated"))
            val login = ProxyLogin.create(ProxyType.HTTP, "tester", "secret")!!
            val config = NetworkProxyConfig(ProxyType.HTTP, HttpProxyAddress.of("localhost", proxy.port)!!, login)
            val client = NetworkProxyRouting(config, system = null).configure(OkHttpClient.Builder()).build()

            assertEquals("authenticated", client.responseBody(Request.Builder().url("http://media.invalid/").build()))
            assertNull(proxy.takeRequest(2, TimeUnit.SECONDS)!!.getHeader("Proxy-Authorization"))
            assertEquals(Credentials.basic("tester", "secret"),
                proxy.takeRequest(2, TimeUnit.SECONDS)!!.getHeader("Proxy-Authorization"))
        }
    }

    @Test
    fun httpsConnectUsesBasicCredentialsWhenTheProxyChallenges() {
        MockWebServer().use { proxy ->
            proxy.enqueue(MockResponse().setResponseCode(407)
                .addHeader("Proxy-Authenticate", "Basic realm=proxy").addHeader("Connection", "close"))
            proxy.enqueue(MockResponse().setResponseCode(403))
            val login = ProxyLogin.create(ProxyType.HTTP, "tester", "secret")!!
            val config = NetworkProxyConfig(ProxyType.HTTP, HttpProxyAddress.of("localhost", proxy.port)!!, login)
            val client = NetworkProxyRouting(config, system = null).configure(OkHttpClient.Builder()).build()

            assertThrows(IOException::class.java) {
                client.responseBody(Request.Builder().url("https://media.invalid/").build())
            }
            assertNull(proxy.takeRequest(2, TimeUnit.SECONDS)!!.getHeader("Proxy-Authorization"))
            val authenticated = proxy.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("CONNECT media.invalid:443 HTTP/1.1", authenticated.requestLine)
            assertEquals(Credentials.basic("tester", "secret"), authenticated.getHeader("Proxy-Authorization"))
        }
    }

    @Test
    fun socks5ResolvesTheDestinationAtTheProxyWithAndWithoutCredentials() {
        verifySocksRequest(null)
        verifySocksRequest(ProxyLogin.create(ProxyType.SOCKS5, "tester", "密碼")!!)
    }

    @Test
    fun socks5CarriesHttpsToAnIpWithoutUsingTheDirectRoute() {
        verifySocksRequest(ProxyLogin.create(ProxyType.SOCKS5, "tester", "secret"), useTls = true)
    }

    private fun verifySocksRequest(login: ProxyLogin?, useTls: Boolean = false) {
        val host = if (useTls) "192.0.2.1" else "media.invalid"
        val certificate = HeldCertificate.Builder().addSubjectAlternativeName(host).build()
        val serverTls = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        ServerSocket(0).use { server ->
            server.soTimeout = 3000
            val exchange = FutureTask {
                server.accept().use { socket ->
                    socket.soTimeout = 3000
                    val input = DataInputStream(socket.getInputStream())
                    val output = socket.getOutputStream()
                    val method = if (login == null) 0 else 2
                    assertEquals(listOf(5, 1, method), List(3) { input.readUnsignedByte() })
                    output.write(byteArrayOf(5, method.toByte()))
                    if (login != null) {
                        assertEquals(1, input.readUnsignedByte())
                        assertEquals(login.username, input.readSizedString())
                        assertEquals(login.password, input.readSizedString())
                        output.write(byteArrayOf(1, 0))
                    }
                    assertEquals(listOf(5, 1, 0, 3), List(4) { input.readUnsignedByte() })
                    assertEquals(host, input.readSizedString())
                    assertEquals(if (useTls) 443 else 80, input.readUnsignedShort())
                    output.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
                    if (useTls) {
                        val tls = serverTls.sslSocketFactory().createSocket(socket, host, 443, true) as SSLSocket
                        tls.useClientMode = false
                        tls.use(::respondToMediaRequest)
                    } else respondToMediaRequest(socket)
                }
            }
            Thread(exchange).apply { isDaemon = true; start() }
            val config = NetworkProxyConfig(ProxyType.SOCKS5, HttpProxyAddress.of("localhost", server.localPort)!!, login)
            val clientTls = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
            val builder = OkHttpClient.Builder().sslSocketFactory(clientTls.sslSocketFactory(), clientTls.trustManager)
            val client = NetworkProxyRouting(config, system = null).configure(builder)
                .callTimeout(4, TimeUnit.SECONDS).build()
            val scheme = if (useTls) "https" else "http"
            assertEquals("ok", client.responseBody(Request.Builder().url("$scheme://$host/media").build()))
            exchange.get(3, TimeUnit.SECONDS)
        }
    }

    private fun respondToMediaRequest(socket: Socket) {
        val reader = socket.getInputStream().bufferedReader()
        assertEquals("GET /media HTTP/1.1", reader.readLine())
        while (!reader.readLine().isNullOrEmpty()) Unit
        socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".toByteArray())
    }

    private fun DataInputStream.readSizedString(): String =
        ByteArray(readUnsignedByte()).also(::readFully).toString(Charsets.UTF_8)

    private fun httpProxy(port: Int) = NetworkProxyConfig(ProxyType.HTTP, HttpProxyAddress.of("localhost", port)!!)

    private fun OkHttpClient.responseBody(request: Request): String =
        newCall(request).execute().use { it.body!!.string() }
}
