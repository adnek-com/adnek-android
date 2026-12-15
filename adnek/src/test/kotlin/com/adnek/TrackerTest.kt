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
        Tracker(7, AppContext("com.example.shop", version = version, lang = "de-DE"), { dir }, transport, {}, {}, clock = clock)
            .also { it.start(); it.sendBacklog() }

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

    @Test fun installReferrerCampaignGoesWithTheInstallOnly() {
        val t = tracker()
        assertTrue(t.firstLaunch)
        t.installReferrer("utm_source=news&gclid=abc&utm_medium=email")
        t.screen("Home", "home", clock.now)
        val (install, screen) = t.queued()
        assertEquals("utm_source=news&utm_medium=email", install.getJSONObject("props").getString("install_referrer"))
        assertFalse(screen.has("props"))
        t.flush(force = true)
        assertFalse(tracker().firstLaunch) // read once: later launches are no install
    }

    @Test fun installReferrerAfterTheInstallWasQueuedRewritesTheQueue() {
        val t = tracker()
        t.setDimension("plan", "pro")
        t.event("first")
        t.installReferrer("utm_campaign=spring")
        t.installReferrer(null) // no referrer (not from Play, library missing): nothing changes
        t.installReferrer("gclid=abc") // no campaign parameters: nothing to send
        val (install, first) = t.queued()
        assertEquals("utm_campaign=spring", install.getJSONObject("props").getString("install_referrer"))
        assertEquals("pro", install.getJSONObject("props").getString("plan"))
        assertFalse(first.getJSONObject("props").has("install_referrer"))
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

    @Test fun everyEventCarriesTheNetworkTypeOfItsTime() {
        var network = "wifi"
        val t = Tracker(7, AppContext("com.example.shop"), { dir }, transport, {}, {}, clock = clock, networkType = { network })
            .also { it.start(); it.sendBacklog() }
        t.event("a")
        network = "offline"
        t.event("b")
        network = ""
        t.event("c")
        assertEquals(listOf("wifi", "wifi", "offline", null), t.queued().map { it.getJSONObject("app").optString("network_type").ifEmpty { null } })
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

    @Test fun revokedConsentRewritesTheQueueFileAtOnce() {
        val t = tracker()
        t.setConsent(true)
        t.setUserId("u-1")
        val installId = t.visitorId
        t.event("x")
        assertTrue(File(dir, "queue").readText().contains(installId))
        t.setConsent(false)
        val onDisk = File(dir, "queue").readText()
        assertFalse(onDisk.contains(installId) || onDisk.contains("u-1") || onDisk.contains("consent"))
        assertEquals(2, onDisk.lines().count { it.contains("\"vid\":\"${t.visitorId}\"") }) // the per-launch id
        t.flush(force = true)
        assertTrue(transport.events(0).none { it.has("consent") || it.has("uid") || it.getString("vid") == installId })
        assertFalse(tracker().hasConsent)
    }

    @Test fun optOutStopsAMultiBatchSendAfterTheRequestInFlight() {
        val t = tracker()
        repeat(Tracker.FLUSH_AT - 2) { t.event("e$it") }
        repeat(100) { t.queue.add(JSONObject().put("ts", clock.now).toString(), clock.now) } // 3 batches
        Adnek.install(t) { } // the worker is busy with this send: posted tasks wait
        transport.onPost = { Adnek.setOptOut(true) }
        try {
            t.flush(force = true)
        } finally {
            Adnek.install(null, null)
        }
        assertEquals(1, transport.bodies.size)
        t.event("after")
        assertEquals(69, t.queue.size) // 119 queued, 50 sent; nothing tracked after the opt-out
    }

    @Test fun atMostFiveExceptionsPerTypeAndMinute() {
        val t = tracker()
        t.flush(force = true)
        repeat(7) { t.exception(IllegalStateException("x"), fatal = false, clock.now) }
        t.exception(IllegalArgumentException("y"), fatal = false, clock.now)
        assertEquals(6, t.queue.size)
        clock.now += 60_000
        t.exception(IllegalStateException("x"), fatal = false, clock.now)
        assertEquals(7, t.queue.size)
    }

    @Test fun screenUrlsAreCutInUtf8Bytes() {
        val t = tracker()
        t.deepLink("utm_source=x")
        t.screen("Long", "ü".repeat(1100), clock.now)
        val url = t.queued().last().getString("url")
        assertTrue(url.toByteArray().size <= MAX_URL)
        assertFalse(url.contains("utm_source")) // no room left for the campaign
    }

    @Test fun debugLogNeverShowsTheUserId() {
        val logs = mutableListOf<String>()
        val t = Tracker(7, AppContext("com.example.shop"), { dir }, transport, {}, { logs += it }, clock = clock).also { it.start() }
        t.setConsent(true)
        t.setUserId("jane-4711")
        t.event("x")
        assertTrue(logs.any { it.startsWith("queued:") && it.contains("\"uid\":\"<uid>\"") })
        assertTrue(logs.none { it.contains("jane-4711") })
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
        val t = Tracker(7, AppContext("com.example.shop"), { dir }, transport, {}, { logs += it }, dryRun = true, clock = clock).also { it.start() }
        t.event("x")
        t.flush(force = true)
        assertEquals(0, t.queue.size)
        assertEquals(0, transport.bodies.size)
        assertTrue(logs.any { it.startsWith("dry run:") && it.contains("\"name\":\"x\"") })
    }
}
