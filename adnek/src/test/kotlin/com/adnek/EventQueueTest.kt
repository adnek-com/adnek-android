package com.adnek

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class EventQueueTest {
    private val now = 1_800_000_000_000L

    @Test fun dropsOldestOverMaxEvents() {
        val q = EventQueue(File(tempDir(), "queue"), maxEvents = 3)
        (1..5).forEach { q.add(event(it, now), now) }
        assertEquals(listOf(3, 4, 5), q.entries.map { org.json.JSONObject(it.json).getInt("n") })
    }

    @Test fun dropsOldestOverMaxBytes() {
        val q = EventQueue(File(tempDir(), "queue"), maxBytes = 250)
        (1..5).forEach { q.add(event(it, now, "x".repeat(80)), now) }
        assertEquals(2, q.size)
    }

    @Test fun persistsAcrossInstances() {
        val f = File(tempDir(), "queue")
        val q = EventQueue(f)
        (1..3).forEach { q.add(event(it, now), now) }
        q.remove(q.entries.take(1))
        q.add(event(4, now), now)
        val reloaded = EventQueue(f)
        assertEquals(q.entries.map { it.json }, reloaded.entries.map { it.json })
        reloaded.clear()
        assertEquals(0, EventQueue(f).size)
    }

    @Test fun skipsUnreadableLines() {
        val f = File(tempDir(), "queue")
        f.writeText(event(1, now) + "\nnot json\n{\"ts\":1\n" + event(2, now) + "\n")
        assertEquals(2, EventQueue(f).size)
    }

    @Test fun batchDropsEventsOlderThan24Hours() {
        val f = File(tempDir(), "queue")
        val q = EventQueue(f)
        q.add(event(1, now - EventQueue.MAX_AGE_MS - 1), now - EventQueue.MAX_AGE_MS - 1)
        q.add(event(2, now - EventQueue.MAX_AGE_MS), now - EventQueue.MAX_AGE_MS)
        assertEquals(1, q.batch(now).size)
        assertEquals(1, EventQueue(f).size) // the drop is persisted
    }

    @Test fun batchHoldsAtMost50EventsAnd60KiB() {
        val q = EventQueue(File(tempDir(), "queue"))
        (1..120).forEach { q.add(event(it, now), now) }
        assertEquals(50, q.batch(now).size)

        val big = EventQueue(File(tempDir(), "queue"))
        (1..10).forEach { big.add(event(it, now, "x".repeat(20_000)), now) }
        assertEquals(3, big.batch(now).size)

        val huge = EventQueue(File(tempDir(), "queue"))
        huge.add(event(1, now, "x".repeat(70_000)), now) // over the limit alone: sent alone (the collector answers 413)
        assertEquals(1, huge.batch(now).size)
    }
}
