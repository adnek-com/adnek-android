package com.adnek

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files

/** Records request bodies and answers with scripted responses (default 202). */
internal class FakeTransport(vararg responses: Response?) : Transport {
    /** Runs before each answer, e.g. to change state while a request is in flight. */
    var onPost: () -> Unit = {}
    val responses = ArrayDeque(responses.toList())
    val bodies = mutableListOf<String>()

    override fun post(body: String): Response? {
        bodies += body
        onPost()
        return if (responses.isEmpty()) Response(202) else responses.removeFirst()
    }

    /** The events of request [i]. */
    fun events(i: Int): List<JSONObject> = JSONArray(bodies[i]).let { a -> List(a.length()) { a.getJSONObject(it) } }
}

class FakeClock(var now: Long = 1_800_000_000_000L) : () -> Long {
    override fun invoke(): Long = now
}

fun tempDir(): File = Files.createTempDirectory("adnek").toFile().apply { deleteOnExit() }

fun event(n: Int, ts: Long, pad: String = ""): String = JSONObject().put("n", n).put("ts", ts).put("pad", pad).toString()
