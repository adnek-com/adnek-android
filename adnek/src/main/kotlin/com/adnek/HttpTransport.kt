package com.adnek

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** [Transport] over HttpURLConnection: no extra dependency, the platform's TLS stack and certificate checks. */
internal class HttpTransport(private val url: String, private val userAgent: String) : Transport {
    override fun post(body: String): Response? {
        var c: HttpURLConnection? = null
        return try {
            c = URL(url).openConnection() as HttpURLConnection
            c.requestMethod = "POST"
            c.connectTimeout = 10_000
            c.readTimeout = 15_000
            c.instanceFollowRedirects = false
            c.useCaches = false
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.setRequestProperty("User-Agent", userAgent)
            val bytes = body.toByteArray(Charsets.UTF_8)
            c.setFixedLengthStreamingMode(bytes.size)
            c.outputStream.use { it.write(bytes) }
            val status = c.responseCode
            // Only a 400 body is used (the list of invalid events). Problem bodies are small; cap it anyway.
            val text = if (status == 400) c.errorStream?.use { readCapped(it, 64 * 1024) }.orEmpty() else ""
            Response(status, text, c.getHeaderField("Retry-After"))
        } catch (_: IOException) {
            null
        } catch (_: RuntimeException) {
            null // e.g. a SecurityException without the INTERNET permission
        } finally {
            c?.disconnect()
        }
    }

    private fun readCapped(s: java.io.InputStream, max: Int): String {
        val buf = ByteArray(max)
        var n = 0
        while (n < max) {
            val r = s.read(buf, n, max - n)
            if (r < 0) break
            n += r
        }
        return String(buf, 0, n, Charsets.UTF_8)
    }
}
