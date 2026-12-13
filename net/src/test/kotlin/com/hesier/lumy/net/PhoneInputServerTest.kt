package com.hesier.lumy.net

import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.Socket
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class PhoneInputServerTest {
    private val received = LinkedBlockingQueue<PhoneInputServer.ServerInput>()
    private fun server(lifetime: Long = 300_000) = PhoneInputServer(
        InetAddress.getByName("127.0.0.1"), "<html>local page</html>", { received.offer(it) }, lifetime,
    )

    private fun request(server: PhoneInputServer, method: String = "POST", path: String = "/submit",
                        token: String = URI(server.url).fragment, origin: String? = server.url.substringBefore("/#"),
                        body: String = "address=example.com&username=user&password=&name=",
                        length: Int = body.toByteArray().size, extra: String = ""): String {
        val uri = URI(server.url)
        return Socket(uri.host, uri.port).use { socket ->
            socket.soTimeout = 3000
            val headers = "$method $path HTTP/1.1\r\nHost: ${uri.authority}\r\n" +
                (origin?.let { "Origin: $it\r\n" } ?: "") +
                "X-Lumy-Token: $token\r\nContent-Type: application/x-www-form-urlencoded\r\n" +
                "Content-Length: $length\r\n$extra\r\n"
            socket.getOutputStream().apply { write(headers.toByteArray()); write(body.toByteArray()); flush() }
            val reader = socket.getInputStream().bufferedReader()
            val response = StringBuilder()
            var contentLength = 0
            while (true) {
                val line = reader.readLine() ?: error("Missing response headers")
                response.append(line).append("\r\n")
                if (line.startsWith("Content-Length:")) contentLength = line.substringAfter(':').trim().toInt()
                if (line.isEmpty()) break
            }
            repeat(contentLength) { response.append(reader.read().also { require(it >= 0) }.toChar()) }
            response.toString()
        }
    }

    @Test fun `search accepts only one nonblank keyword and consumes the code once`() {
        val queries = LinkedBlockingQueue<String>()
        PhoneInputServer.search(InetAddress.getByName("127.0.0.1"), "search") { queries.offer(it) }.use { s ->
            assertTrue(request(s, body = "query=test", token = "wrong").startsWith("HTTP/1.1 403"))
            for (body in listOf("query=++", "query=a%0Ab", "query=a&query=b", "query=x&password=y",
                "address=example.com&username=user", "query=" + "x".repeat(257))) {
                assertTrue(request(s, body = body).startsWith("HTTP/1.1 400"))
            }
            assertTrue(queries.isEmpty())
            val query = "流浪地球 + A&B"
            val response = request(s, body = "query=" + URLEncoder.encode(" $query ", "UTF-8"))
            assertTrue(response.startsWith("HTTP/1.1 200"))
            assertEquals(query, queries.poll(2, TimeUnit.SECONDS))
            assertFalse(s.isRunning)
            assertTrue(runCatching { request(s, body = "query=again") }.isFailure)
        }
    }

    @Test fun `login rejects search fields`() = server().use { s ->
        assertTrue(request(s, body = "address=example.com&username=user&query=x").startsWith("HTTP/1.1 400"))
        assertTrue(received.isEmpty())
    }

    @Test fun `page is local and not cacheable`() = server().use { s ->
        val token = URI(s.url).fragment
        assertTrue(token.matches(Regex("[A-Za-z0-9_-]{12}")))
        val response = request(s, method = "GET", path = "/")
        assertTrue(response.startsWith("HTTP/1.1 200"))
        assertTrue(response.contains("Cache-Control: no-store"))
        assertTrue(response.endsWith("<html>local page</html>"))
        assertFalse(response.contains(token))
    }

    @Test fun `credentials preserve unicode punctuation whitespace and empty passwords`() = server().use { s ->
        fun enc(text: String) = URLEncoder.encode(text, "UTF-8")
        val password = " +&=密碼 \n"
        val response = request(s, body = "address=${enc("https://example.com/emby")}&username=${enc(" 用户 ")}&password=${enc(password)}&name=${enc("客厅")}")
        assertTrue(response.startsWith("HTTP/1.1 200"))
        assertEquals(PhoneInputServer.ServerInput("https://example.com/emby", "用户", password, "客厅"), received.poll(2, TimeUnit.SECONDS))
        assertFalse(s.isRunning)
        assertFalse(response.contains(password))
        assertTrue(runCatching { request(s) }.isFailure)
    }

    @Test fun `all supported proxy protocols preserve authentication in the submission only`() {
        for (type in ProxyType.entries) {
            server().use { s ->
                val response = request(s, body = "address=example.com&username=user" +
                    "&proxy_mode=${type.name}&proxy_host=%5B%3A%3A1%5D&proxy_port=7890" +
                    "&proxy_auth=on&proxy_username=proxy-user&proxy_password=secret%2Bvalue")
                assertTrue(response.startsWith("HTTP/1.1 200"))
                val config = checkNotNull(received.poll(2, TimeUnit.SECONDS)?.proxy?.config)
                assertEquals(type, config.type)
                assertEquals("[::1]:7890", config.address.authority)
                assertEquals("proxy-user", config.username)
                assertEquals("secret+value", config.password)
                assertFalse(response.contains("secret"))
            }
        }
    }

    @Test fun `off is distinct from keeping the TV proxy setting`() = server().use { s ->
        assertTrue(request(s, body = "address=example.com&username=user&proxy_mode=off").startsWith("HTTP/1.1 200"))
        val proxy = checkNotNull(received.poll(2, TimeUnit.SECONDS)?.proxy)
        assertNull(proxy.config)
    }

    @Test fun `invalid proxy configuration can be corrected with the same QR code`() = server().use { s ->
        val login = "address=example.com&username=user"
        val proxy = "&proxy_mode=HTTPS&proxy_host=proxy.example"
        for (suffix in listOf(
            "&proxy_mode=FTP",
            proxy + "&proxy_port=65536",
            "&proxy_mode=HTTP&proxy_host=http%3A%2F%2Fproxy.example&proxy_port=80",
            proxy + "&proxy_port=7890&proxy_auth=on&proxy_username=user",
            proxy + "&proxy_port=7890&proxy_auth=on&proxy_username=bad%3Auser&proxy_password=password",
        )) {
            assertTrue(request(s, body = login + suffix).startsWith("HTTP/1.1 400"))
        }
        assertTrue(received.isEmpty())
        assertTrue(request(s, body = login + proxy + "&proxy_port=7890").startsWith("HTTP/1.1 200"))
        val config = checkNotNull(received.poll(2, TimeUnit.SECONDS)?.proxy?.config)
        assertEquals("proxy.example:7890", config.address.authority)
        assertNull(config.username)
        assertNull(config.password)
    }

    @Test fun `wrong token and foreign or absent origins cannot submit`() = server().use { s ->
        assertTrue(request(s, token = "wrong").startsWith("HTTP/1.1 403"))
        assertTrue(request(s, origin = "https://attacker.example").startsWith("HTTP/1.1 403"))
        assertTrue(request(s, origin = null).startsWith("HTTP/1.1 403"))
        assertTrue(received.isEmpty())
        assertTrue(request(s).startsWith("HTTP/1.1 200"))
    }

    @Test fun `bad inputs oversized bodies and duplicate fields can be retried`() = server().use { s ->
        for (body in listOf("address=ftp://example.com&username=u", "address=example.com&username=", "address=example.com&username=u&username=v", "address=%GG&username=u")) {
            assertTrue(request(s, body = body).startsWith("HTTP/1.1 400"))
        }
        assertTrue(request(s, length = 25000).startsWith("HTTP/1.1 413"))
        assertTrue(request(s, extra = "Transfer-Encoding: chunked\r\n").startsWith("HTTP/1.1 400"))
        assertTrue(received.isEmpty())
        assertTrue(request(s).startsWith("HTTP/1.1 200"))
    }

    @Test fun `expired code cannot accept credentials`() = server(lifetime = 0).use { s ->
        runCatching { request(s) }
        assertNull(received.poll(100, TimeUnit.MILLISECONDS))
    }

    @Test fun `closing receiver releases port and aborts incomplete request`() {
        val s = server()
        val uri = URI(s.url)
        Socket(uri.host, uri.port).use { socket ->
            socket.soTimeout = 3000
            socket.getOutputStream().apply { write("POST /submit HTTP/1.1\r\n".toByteArray()); flush() }
            s.close()
            assertFalse(s.isRunning)
        }
        assertTrue(runCatching { request(s) }.isFailure)
        assertTrue(received.isEmpty())
    }
}
