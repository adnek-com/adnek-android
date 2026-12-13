package com.adnek

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class TrackerTest {
    private val dir = tempDir()
    private val clock = FakeClock()
    private var transport = FakeTransport()
    private val uuid = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")

    private fun tracker(version: String = "1.0") =
        Tracker(7, AppContext("com.example.shop", version = version, lang = "de-DE"), dir, transport, {}, {}, clock = clock)
            .also { it.start() }

    private fun Tracker.queued() = queue.entries.map { JSONObject(it.json) }
    private fun Tracker.event(name: String) = track("event", JSONObject().put("name", name), clock.now)

    @Test fun installIsSentWithTheFirstEventAndItsUrl() {
        val t = tracker()
        t.deepLink("utm_source=news")
        t.screen("Checkout", "checkout", clock.now)
        val (install, screen) = t.queued()
        assertEquals("app_install", install.getString("type"))
        assertEquals("app://com.example.shop/checkout?utm_source=news", install.getString("url"))
        assertEquals(screen.getString("url"), install.getString("url"))
        assertEquals(screen.getString("vid"), install.getString("vid"))
        assertEquals("Checkout", screen.getString("title"))

        t.screen("Payment", "checkout/payment", clock.now)
        t.event("pay")
        assertEquals("app://com.example.shop/checkout/payment", t.queued()[2].getString("url")) // campaign used once
        assertEquals("app://com.example.shop/checkout/payment", t.queued()[3].getString("url")) // events: last screen
    }

    @Test fun updateCarriesThePreviousVersionAndSameVersionSendsNothing() {
        tracker("1.0").flush(force = true)
        transport = FakeTransport()
        tracker("1.0").also { it.event("x") }.also { assertEquals(listOf("event"), it.queued().map { e -> e.getString("type") }) }.flush(force = true)

        transport = FakeTransport()
        val t = tracker("1.1")
        t.flush(force = true) // without an event, the next flush sends it
        val update = transport.events(0).single()
        assertEquals("app_update", update.getString("type"))
        assertEquals("1.0", update.getJSONObject("props").getString("prev_version"))
        assertEquals("app://com.example.shop/", update.getString("url"))
    }

    @Test fun everyEventCarriesContextTsAndAFreshEid() {
        val t = tracker()
        t.event("a")
        clock.now += 5
        t.event("b")
        val (install, a, b) = t.queued()
        assertEquals(listOf(clock.now - 5, clock.now - 5, clock.now), listOf(install, a, b).map { it.getLong("ts") })
        assertTrue(listOf(install, a, b).all { uuid.matches(it.getString("eid")) })
        assertEquals(3, listOf(install, a, b).map { it.getString("eid") }.toSet().size)
        assertEquals(7, a.getInt("site"))
        assertEquals("android", a.getJSONObject("app").getString("platform"))
        assertEquals("de-DE", a.getString("lang"))
        assertFalse(a.has("sent"))
    }

    @Test fun withoutConsentTheVisitorIdIsPerLaunchAndNotStored() {
        val first = tracker()
        first.event("a")
        val vid = first.queued().last().getString("vid")
        assertTrue(Regex("^[0-9a-f]{16}$").matches(vid))
        assertFalse(first.queued().last().has("consent"))
        assertFalse(File(dir, "state").readText().contains(vid))
        assertNotEquals(vid, tracker().visitorId)
    }

    @Test fun consentPersistsTheInstallIdAndSendsTheUserId() {
        val t = tracker()
        t.setUserId("u-1")
        t.event("before")
        t.setConsent(true)
        t.event("after")
        val (_, before, after) = t.queued()
        assertFalse(before.has("uid") || before.has("consent"))
        assertTrue(after.getBoolean("consent"))
        assertEquals("u-1", after.getString("uid"))
        assertEquals(t.visitorId, after.getString("vid"))
        assertEquals(t.visitorId, tracker().visitorId) // same id after a restart
        assertTrue(tracker().hasConsent)
    }

    @Test fun revokedConsentStripsQueuedEventsAtSend() {
        val t = tracker()
        t.setConsent(true)
        t.setUserId("u-1")
        val installId = t.visitorId
        t.event("x")
        t.setConsent(false)
        t.flush(force = true)
        val sent = transport.events(0)
        assertTrue(sent.none { it.has("consent") || it.has("uid") || it.getString("vid") == installId })
        assertFalse(tracker().hasConsent)
    }

    @Test fun optOutClearsTheQueueStopsTrackingAndPersists() {
        val t = tracker()
        t.event("x")
        t.setOptOut(true)
        t.event("y")
        assertEquals(0, t.queue.size)
        val again = tracker()
        again.event("z")
        assertEquals(0, again.queue.size)
        again.setOptOut(false)
        again.event("z")
        assertEquals(1, again.queue.size)
    }

    @Test fun crashIsWrittenSynchronouslyAndQueuedAtNextLaunch() {
        val t = tracker()
        t.screen("Cart", "cart", clock.now)
        t.persistCrash(IllegalStateException("card 4111111111111111 of jane@example.com"))
        assertTrue(File(dir, "crash").exists())

        transport = FakeTransport(Response(503))
        val next = tracker()
        assertFalse(File(dir, "crash").exists())
        val crash = next.queued().last()
        assertEquals("exception", crash.getString("type"))
        assertEquals("java.lang.IllegalStateException", crash.getString("name"))
        assertEquals("card <num> of <email>", crash.getJSONObject("props").getString("message"))
        assertEquals("1", crash.getJSONObject("props").getString("fatal"))
        assertEquals("app://com.example.shop/cart", crash.getString("url"))
        assertTrue(crash.getString("stack").contains("TrackerTest"))
        assertFalse(crash.getString("stack").contains("jane@"))
        assertEquals(1, transport.bodies.size) // sent at start
    }

    @Test fun crashBeforeTheFirstEventKeepsTheInstall() {
        tracker().persistCrash(RuntimeException("boom"))
        tracker()
        assertEquals(listOf("app_install", "exception"), transport.events(0).map { it.getString("type") })
    }

    @Test fun exceptionFieldsAreCut() {
        val f = Tracker.exceptionFields(RuntimeException("m".repeat(300)), fatal = false)
        assertEquals(256, f.getJSONObject("props").getString("message").length)
        assertEquals("0", f.getJSONObject("props").getString("fatal"))
        val deep = (1..2000).fold(RuntimeException("root") as Throwable) { c, i -> RuntimeException("level $i", c) }
        assertTrue(Tracker.exceptionFields(deep, fatal = true).getString("stack").toByteArray().size <= MAX_STACK_BYTES)
    }

    @Test fun flushesOnceTwentyEventsAreQueued() {
        val t = tracker()
        repeat(Tracker.FLUSH_AT - 2) { t.event("e$it") }
        assertEquals(0, transport.bodies.size)
        t.event("last")
        assertEquals(Tracker.FLUSH_AT, transport.events(0).size)
    }

    @Test fun dryRunQueuesNothing() {
        val logs = mutableListOf<String>()
        val t = Tracker(7, AppContext("com.example.shop"), dir, transport, {}, { logs += it }, dryRun = true, clock = clock).also { it.start() }
        t.event("x")
        t.flush(force = true)
        assertEquals(0, t.queue.size)
        assertEquals(0, transport.bodies.size)
        assertTrue(logs.any { it.startsWith("dry run:") && it.contains("\"name\":\"x\"") })
    }
}
