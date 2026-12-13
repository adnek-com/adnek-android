package com.adnek

import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.InetSocketAddress

/** [HttpTransport] against a local HTTP server. */
class HttpTransportTest {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val url = "http://127.0.0.1:${server.address.port}/api/event"
    private var request: Triple<String, String, String>? = null // content type, user agent, body

    private fun answer(status: Int, body: String = "", retryAfter: String? = null) {
        server.createContext("/api/event") { x ->
            request = Triple(x.requestHeaders.getFirst("Content-Type"), x.requestHeaders.getFirst("User-Agent"), x.requestBody.readBytes().decodeToString())
            retryAfter?.let { x.responseHeaders.add("Retry-After", it) }
            val bytes = body.toByteArray()
            x.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            x.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    @After fun tearDown() = server.stop(0)

    @Test fun postsJsonWithUserAgent() {
        answer(202)
        val res = HttpTransport(url, "adnek-android/test").post("""[{"name":"ü"}]""")!!
        assertEquals(202, res.status)
        assertEquals(Triple("application/json", "adnek-android/test", """[{"name":"ü"}]"""), request)
    }

    @Test fun readsTheBodyOfA400() {
        answer(400, """{"invalid":[{"index":0}]}""")
        assertEquals("""{"invalid":[{"index":0}]}""", HttpTransport(url, "ua").post("[]")!!.body)
    }

    @Test fun readsRetryAfter() {
        answer(429, retryAfter = "30")
        val res = HttpTransport(url, "ua").post("[]")!!
        assertEquals(429, res.status)
        assertEquals("30", res.retryAfter)
    }

    @Test fun networkErrorIsNull() {
        server.start()
        server.stop(0) // nothing listens on the port any more
        assertNull(HttpTransport(url, "ua").post("[]"))
    }
}
