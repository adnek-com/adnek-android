package com.adnek

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.random.Random

class DispatcherTest {
    private val clock = FakeClock()
    private val queue = EventQueue(File(tempDir(), "queue"))
    private val retries = mutableListOf<Long>()
    private var stopped = false

    private fun dispatcher(t: FakeTransport, random: Random = Random(1)) =
        Dispatcher(queue, t, { stopped }, { retries += it }, {}, clock, random)

    private fun fill(n: Int) = (0 until n).forEach { queue.add(event(it, clock.now), clock.now) }
    private fun queued() = queue.entries.map { JSONObject(it.json).getInt("n") }

    @Test fun sendsInBatchesOf50AndEmptiesTheQueue() {
        fill(120)
        val t = FakeTransport()
        dispatcher(t).flush()
        assertEquals(listOf(50, 50, 20), t.bodies.indices.map { t.events(it).size })
        assertEquals(0, queue.size)
    }

    @Test fun sentIsSetPerAttemptAndEventsAreResentUnchanged() {
        fill(2)
        val t = FakeTransport(Response(503))
        val d = dispatcher(t)
        d.flush()
        clock.now += 60_000
        d.flush(force = true)
        val (first, second) = t.events(0) to t.events(1)
        assertEquals(listOf(clock.now - 60_000, clock.now - 60_000), first.map { it.getLong("sent") })
        assertEquals(listOf(clock.now, clock.now), second.map { it.getLong("sent") })
        first.indices.forEach { i ->
            assertEquals(first[i].apply { remove("sent") }.toString(), second[i].apply { remove("sent") }.toString())
        }
        assertTrue(queue.entries.none { it.json.contains("sent") }) // never stored
    }

    @Test fun badRequestDropsExactlyTheListedEventsAndResendsTheRest() {
        fill(5)
        val body = """{"title":"Invalid payload","invalid":[{"index":1,"detail":"event 1: x"},{"index":4,"detail":"event 4: y"},{"index":9}]}"""
        val t = FakeTransport(Response(400, body))
        dispatcher(t).flush()
        assertEquals(2, t.bodies.size)
        assertEquals(listOf(0, 2, 3), t.events(1).map { it.getInt("n") })
        assertEquals(0, queue.size)
    }

    @Test fun badRequestWithoutListSendsOneByOne() {
        fill(3)
        val t = FakeTransport(Response(400, "not json"), Response(202), Response(400), Response(202))
        dispatcher(t).flush()
        assertEquals(listOf(3, 1, 1, 1), t.bodies.indices.map { t.events(it).size })
        assertEquals(0, queue.size)
    }

    @Test fun payloadTooLargeSplitsAndDropsASingleEvent() {
        fill(4)
        val t = FakeTransport(Response(413), Response(413), Response(202), Response(413), Response(202))
        dispatcher(t).flush()
        // [0..3] → [0,1] → [0] ok, [1] dropped → [2,3] ok
        assertEquals(listOf(listOf(0, 1, 2, 3), listOf(0, 1), listOf(0), listOf(1), listOf(2, 3)), t.bodies.indices.map { i -> t.events(i).map { it.getInt("n") } })
        assertEquals(0, queue.size)
    }

    @Test fun tooManyRequestsWaitsForRetryAfter() {
        fill(1)
        val t = FakeTransport(Response(429, retryAfter = " 120 "))
        val d = dispatcher(t)
        d.flush()
        assertEquals(listOf(120_000L), retries)
        assertEquals(clock.now + 120_000, d.blockedUntil)
        d.flush() // blocked: no request
        assertEquals(1, t.bodies.size)
        clock.now += 120_000
        d.flush()
        assertEquals(2, t.bodies.size)
        assertNull(d.blockedUntil)
        assertEquals(0, queue.size)
    }

    @Test fun serverErrorsBackOffExponentiallyWithJitterUpTo5Minutes() {
        fill(1)
        val t = FakeTransport(*Array(12) { if (it % 2 == 0) Response(500) else null })
        val d = dispatcher(t)
        repeat(12) { d.flush(force = true) }
        retries.forEachIndexed { i, delay ->
            val base = minOf(2_000L shl i, 300_000L)
            assertTrue("attempt $i: $delay", delay in base / 2..base)
        }
        assertEquals(300_000L, minOf(2_000L shl 11, 300_000L))
        assertEquals(1, queue.size) // kept
    }

    @Test fun successResetsTheBackoff() {
        fill(1)
        val t = FakeTransport(Response(500), Response(500), Response(202), Response(500))
        val d = dispatcher(t)
        d.flush(force = true)
        d.flush(force = true)
        d.flush(force = true)
        fill(1)
        d.flush()
        assertTrue(retries.last() in 1_000L..2_000L)
    }

    @Test fun invalidListParsing() {
        assertEquals(mapOf(0 to "a"), Dispatcher.invalid("""{"invalid":[{"index":0,"detail":"a"},{"index":-1},{"index":"2"},3]}""", 2))
        assertNull(Dispatcher.invalid("""{"invalid":[{"index":5}]}""", 2))
        assertNull(Dispatcher.invalid("""{"detail":"x"}""", 2))
        assertNull(Dispatcher.invalid(null, 2))
    }

    @Test fun forceDoesNotBypassRetryAfterButABackoff() {
        fill(1)
        val t = FakeTransport(Response(429, retryAfter = "60"), Response(503))
        val d = dispatcher(t)
        d.flush()
        d.flush(force = true) // rate limited: no request
        assertEquals(1, t.bodies.size)
        clock.now += 60_000
        d.flush(force = true) // 503: backoff
        d.flush(force = true) // a backoff gives way to force
        assertEquals(3, t.bodies.size)
        assertEquals(0, queue.size)
    }

    @Test fun retryAfterZeroWaitsAtLeastOneSecond() {
        fill(1)
        val t = FakeTransport(Response(429, retryAfter = "0"))
        val d = dispatcher(t)
        d.flush()
        d.flush(force = true)
        assertEquals(listOf(1_000L), retries)
        assertEquals(1, t.bodies.size)
    }

    @Test fun stopsBetweenBatchesWhenStopped() {
        fill(120)
        val t = FakeTransport()
        t.onPost = { stopped = true } // opt-out while the first request is in flight
        dispatcher(t).flush()
        assertEquals(1, t.bodies.size)
        assertEquals(70, queue.size)
    }

    @Test fun sentEventsLeaveTheFileOncePerRun() {
        val file = File(tempDir(), "queue")
        val q = EventQueue(file)
        (0 until 120).forEach { q.add(event(it, clock.now), clock.now) }
        val linesSeen = mutableListOf<Int>()
        val t = FakeTransport()
        t.onPost = { linesSeen += file.readLines().size }
        Dispatcher(q, t, { false }, {}, {}, clock).flush()
        assertEquals(listOf(120, 120, 120), linesSeen) // not rewritten per batch
        assertEquals(0, EventQueue(file).size) // but at the end of the run
    }
}
