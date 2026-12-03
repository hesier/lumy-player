package com.hesier.lumy.net

import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket

class HttpsProxyRoutingTest {
    @Test
    fun httpDestinationUsesAuthenticatedTlsProxy() {
        val proxyCertificate = certificate("localhost")
        MockWebServer().use { proxy ->
            proxy.useHttps(serverTls(proxyCertificate).sslSocketFactory(), false)
            proxy.enqueue(MockResponse().setResponseCode(407).addHeader("Proxy-Authenticate", "Basic realm=proxy"))
            proxy.enqueue(MockResponse().setBody("proxied"))
            val client = client(proxy.port, proxyCertificate, authenticate = true)

            assertEquals("proxied", client.get("http://media.invalid/movie"))
            val first = proxy.takeRequest(2, TimeUnit.SECONDS)!!
            val second = proxy.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("GET http://media.invalid/movie HTTP/1.1", first.requestLine)
            assertNull(first.getHeader("Proxy-Authorization"))
            assertEquals(Credentials.basic("tester", "secret"), second.getHeader("Proxy-Authorization"))
        }
    }

    @Test
    fun httpsDestinationNegotiatesItsOwnTlsInsideTheProxyTunnel() {
        val proxyCertificate = certificate("localhost")
        val originCertificate = certificate("media.invalid")
        val outer = serverTls(proxyCertificate).sslSocketFactory()
        val inner = serverTls(originCertificate).sslSocketFactory()
        ServerSocket(0).use { listener ->
            listener.soTimeout = 3000
            val serve = FutureTask {
                listener.accept().use { socket ->
                    socket.soTimeout = 3000
                    (outer.createSocket(socket, "localhost", listener.localPort, true) as SSLSocket).use { proxy ->
                        proxy.useClientMode = false
                        val reader = proxy.inputStream.bufferedReader()
                        assertEquals("CONNECT media.invalid:443 HTTP/1.1", reader.readLine())
                        readHeaders(reader)
                        proxy.outputStream.write(
                            ("HTTP/1.1 407 Proxy Authentication Required\r\nContent-Length: 0\r\n" +
                                "Proxy-Authenticate: Basic realm=proxy\r\n\r\n").toByteArray(),
                        )
                        assertEquals("CONNECT media.invalid:443 HTTP/1.1", reader.readLine())
                        val credentials = generateSequence(reader::readLine).takeWhile(String::isNotEmpty)
                            .firstOrNull { it.startsWith("Proxy-Authorization:", ignoreCase = true) }
                        assertEquals("Proxy-Authorization: " + Credentials.basic("tester", "secret"), credentials)
                        readHeaders(reader)
                        proxy.outputStream.write("HTTP/1.1 200 Connection established\r\n\r\n".toByteArray())
                        (inner.createSocket(proxy, "media.invalid", 443, true) as SSLSocket).use { origin ->
                            origin.useClientMode = false
                            respond(origin)
                        }
                    }
                }
            }
            Thread(serve).apply { isDaemon = true; start() }
            val client = client(listener.localPort, proxyCertificate, originCertificate, authenticate = true)
            assertEquals("ok", client.get("https://media.invalid/movie"))
            serve.get(4, TimeUnit.SECONDS)
        }
    }

    @Test
    fun rejectsWrongProxyHostnameBeforeSendingCredentialsOrFallingBack() {
        val proxyCertificate = certificate("wrong.invalid")
        MockWebServer().use { proxy ->
            MockWebServer().use { origin ->
                proxy.useHttps(serverTls(proxyCertificate).sslSocketFactory(), false)
                val client = client(proxy.port, proxyCertificate, authenticate = true)
                assertThrows(SSLPeerUnverifiedException::class.java) { client.get(origin.url("/movie").toString()) }
                assertEquals(0, origin.requestCount)
                assertEquals(0, proxy.requestCount)
            }
        }
    }

    @Test
    fun rejectsUntrustedProxyCertificate() {
        val proxyCertificate = certificate("localhost")
        MockWebServer().use { proxy ->
            proxy.useHttps(serverTls(proxyCertificate).sslSocketFactory(), false)
            val client = client(proxy.port, certificate("localhost"))
            assertThrows(SSLHandshakeException::class.java) { client.get("http://media.invalid/movie") }
            assertEquals(0, proxy.requestCount)
        }
    }

    private fun client(port: Int, vararg certs: HeldCertificate, authenticate: Boolean = false): OkHttpClient {
        val auth = if (authenticate) ProxyLogin.create(ProxyType.HTTPS, "tester", "secret") else null
        val proxy = NetworkProxyConfig(ProxyType.HTTPS, checkNotNull(HttpProxyAddress.of("localhost", port)), auth)
        val trust = HandshakeCertificates.Builder().apply {
            certs.forEach { addTrustedCertificate(it.certificate) }
        }.build()
        return NetworkProxyRouting(proxy, system = null).configure(
            OkHttpClient.Builder().sslSocketFactory(trust.sslSocketFactory(), trust.trustManager)
                .retryOnConnectionFailure(false).callTimeout(5, TimeUnit.SECONDS),
        ).build()
    }

    private fun respond(socket: Socket) {
        val reader = socket.inputStream.bufferedReader()
        assertEquals("GET /movie HTTP/1.1", reader.readLine())
        readHeaders(reader)
        socket.outputStream.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".toByteArray())
    }

    private fun readHeaders(reader: java.io.BufferedReader) {
        while (!reader.readLine().isNullOrEmpty()) Unit
    }

    private fun certificate(host: String) = HeldCertificate.Builder().addSubjectAlternativeName(host).build()
    private fun serverTls(certificate: HeldCertificate) = HandshakeCertificates.Builder().heldCertificate(certificate).build()

    private fun OkHttpClient.get(url: String): String =
        newCall(Request.Builder().url(url).build()).execute().use { checkNotNull(it.body).string() }
}
