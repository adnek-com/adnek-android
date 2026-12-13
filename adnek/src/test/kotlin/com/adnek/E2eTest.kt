package com.adnek

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.Executor

/**
 * Runs the real SDK (Tracker, EventQueue, Dispatcher, HttpTransport, the public API and the crash handler) against a
 * running adnek, like an app would. Skipped unless `ADNEK_E2E_URL` (e.g. `http://127.0.0.1:8080`) and `ADNEK_E2E_SITE`
 * (the id of an app site with domain `com.example.shop`, manual goal 1 and a goal on screen `/checkout`) are set:
 *
 *     ADNEK_E2E_URL=http://127.0.0.1:28080 ADNEK_E2E_SITE=1 ./gradlew :adnek:testDebugUnitTest --tests '*E2eTest*'
 *
 * The test asserts what the device sees (statuses, the queue and state files); what adnek counts is checked with its
 * query API afterwards. Run it on a fresh site, not between 00:00 and 03:00 (the offline launch is three hours back).
 * [lostResponseIsCountedOnce] waits 35 s.
 */
class E2eTest {
    private val endpoint = System.getenv("ADNEK_E2E_URL").orEmpty()
    private val site = System.getenv("ADNEK_E2E_SITE")?.toIntOrNull() ?: 0
    private val warnings = mutableListOf<String>()
    private val originalHandler = Thread.getDefaultUncaughtExceptionHandler()

    class CheckoutError(message: String) : Exception(message)

    /** The network: records requests and statuses; offline it fails like a dead connection; it can lose a response. */
    private inner class Net(ctx: AppContext) : Transport {
        private val real = HttpTransport(eventUrl(endpoint, allowLocalHttp = true), ctx.userAgent)
        var online = true
        var loseNextResponse = false
        val bodies = mutableListOf<String>()
        val statuses = mutableListOf<Int>()

        override fun post(body: String): Response? {
            if (!online) return null
            bodies += body
            val res = real.post(body)
            statuses += res?.status ?: 0
            if (loseNextResponse) {
                loseNextResponse = false
                return null // the server stored it, the app never heard back
            }
            return res
        }

        fun events(): List<JSONObject> = bodies.flatMap { b -> JSONArray(b).let { a -> List(a.length()) { a.getJSONObject(it) } } }
    }

    private class Phone(val model: String, val os: String, var offsetMs: Long = 0) {
        val dir: File = tempDir()
        val clock = { System.currentTimeMillis() + offsetMs }
        fun ctx(version: String, build: String) =
            AppContext("com.example.shop", version, build, os, model, "mobile", "411x914", "de-DE")
    }

    @Before fun setUp() {
        assumeTrue("set ADNEK_E2E_URL and ADNEK_E2E_SITE to run", endpoint.isNotEmpty() && site > 0)
        Adnek.warn = { warnings += it }
    }

    @After fun tearDown() {
        Adnek.install(null, null)
        Adnek.clock = System::currentTimeMillis
        Thread.setDefaultUncaughtExceptionHandler(originalHandler)
    }

    /** A launch: the facade with its tasks inline; with [crashes] through [Adnek.begin], which installs the handler. */
    private fun launch(phone: Phone, ctx: AppContext, net: Net, crashes: Boolean = false): Tracker {
        val t = Tracker(site, ctx, { phone.dir }, net, {}, { println("adnek: $it") }, clock = phone.clock)
        Adnek.clock = phone.clock
        if (crashes) {
            Adnek.begin(t, Executor { it.run() }, captureCrashes = true)
        } else {
            Adnek.install(t) { it.run() }
            t.start()
            t.sendBacklog()
        }
        return t
    }

    private fun checkoutError(msg: String) = CheckoutError(msg) // one call site: identical stack traces

    private fun crashOnAThread() {
        Thread { throw IllegalStateException("cart state lost for order 12345678") }.apply { start(); join() }
    }

    private fun assertSent(net: Net, t: Tracker) {
        assertEquals("queue after flush", 0, t.queue.size)
        assertTrue("statuses ${net.statuses}", net.statuses.all { it == 202 })
    }

    @Test fun appLifecycle() {
        val pixel = Phone("Pixel 8", "15")

        // 1. Fresh install of 1.2.0 (42), opened from a newsletter link, cookieless; a user id without consent stays local.
        val v12 = pixel.ctx("1.2.0", "42")
        var net = Net(v12)
        var t = launch(pixel, v12, net)
        Adnek.setUserId("user-42")
        Adnek.trackDeepLink("shop://open?utm_source=newsletter&utm_medium=email&utm_campaign=xmas&ref=secret")
        Adnek.trackScreen("Home")
        Adnek.trackScreen("Product Detail")
        Adnek.trackScreen("Checkout")
        Adnek.trackEvent("add_to_wishlist", props = mapOf("sku" to "MUG-1", "color" to "red"))
        Adnek.trackGoal(1, 10.0)
        Adnek.trackSearch("red mug", count = 0)
        val mug = AdnekItem("MUG-1", "Red Mug", "Kitchen", 12.35, 2)
        Adnek.trackProductView(mug)
        Adnek.trackCartUpdate(listOf(mug), 24.70)
        Adnek.trackOrder("A-10023", 34.70, listOf(mug), shipping = 10.0, currency = "EUR")
        for (who in listOf("4111111111111111 declined for jane@example.com", "5500000000000004 declined for max@example.org")) {
            Adnek.trackException(checkoutError("card $who")) // identical stack traces: one group of 2
        }
        Adnek.flush()
        assertSent(net, t)
        val first = net.events()
        assertEquals("app_install", first[0].getString("type"))
        assertEquals("app://com.example.shop/home?utm_source=newsletter&utm_medium=email&utm_campaign=xmas", first[0].getString("url"))
        assertTrue(first.none { it.has("uid") || it.has("consent") })
        assertEquals(1, first.map { it.getString("vid") }.toSet().size)
        assertFalse(File(pixel.dir, "state").readText().contains("vid="))
        assertTrue(first.filter { it.getString("type") == "exception" }.all { "<num>" in it.getString("stack") })

        // 2. Same version, three hours earlier and offline: everything stays queued, then the app crashes.
        pixel.offsetMs = -3 * 3600_000L
        net = Net(v12).apply { online = false }
        Thread.setDefaultUncaughtExceptionHandler { _, _ -> } // stands in for the platform's handler (it would end the process)
        t = launch(pixel, v12, net, crashes = true)
        Adnek.trackScreen("Home")
        repeat(55) { Adnek.trackEvent("scroll_item", props = mapOf("i" to it)) }
        Adnek.trackScreen("Cart")
        crashOnAThread()
        Thread.setDefaultUncaughtExceptionHandler(originalHandler)
        assertEquals(57, t.queue.size)
        assertTrue(File(pixel.dir, "crash").readText().contains("IllegalStateException"))
        pixel.offsetMs = 0

        // 3. Update to 1.3.0 (50): the backlog (57 + the crash) goes out in two batches; then consent and a user id.
        val v13 = pixel.ctx("1.3.0", "50")
        net = Net(v13)
        t = launch(pixel, v13, net)
        assertEquals(listOf(50, 8), net.bodies.map { JSONArray(it).length() })
        assertTrue(net.events().any { it.getString("type") == "exception" && it.getJSONObject("props").getString("fatal") == "1" })
        Adnek.setConsent(true)
        Adnek.setUserId("user-42")
        Adnek.trackScreen("Home")
        Adnek.trackScreen("Settings")
        Adnek.flush()
        assertSent(net, t)
        val installId = File(pixel.dir, "state").readLines().first { it.startsWith("vid=") }.substringAfter("=")
        val consented = net.events().filter { it.optBoolean("consent") }
        assertEquals(listOf("app_update", "pageview", "pageview"), consented.map { it.getString("type") })
        assertTrue(consented.all { it.getString("vid") == installId && it.getString("uid") == "user-42" })

        // 4. Next launch, consent kept: Orders; then a queued screen, consent revoked (queue file rewritten), Profile.
        net = Net(v13)
        t = launch(pixel, v13, net)
        Adnek.setUserId("user-42")
        Adnek.trackScreen("Orders")
        Adnek.flush()
        assertSent(net, t)
        assertEquals(installId, net.events().single().getString("vid"))
        Adnek.trackScreen("Account")
        assertTrue(File(pixel.dir, "queue").readText().contains(installId))
        Adnek.setConsent(false)
        val queued = File(pixel.dir, "queue").readText()
        assertFalse(queued, queued.contains(installId) || queued.contains("user-42") || queued.contains("consent"))
        assertFalse(File(pixel.dir, "state").readText().contains("vid="))
        Adnek.trackScreen("Profile")
        Adnek.flush()
        assertSent(net, t)
        assertTrue(net.events().drop(1).none { it.has("uid") || it.has("consent") || it.getString("vid") == installId })

        // 5. Another phone whose clock is three days behind: kept, at the corrected time.
        val galaxy = Phone("Galaxy S23", "14", offsetMs = -3 * 86_400_000L)
        val g = galaxy.ctx("1.3.0", "50")
        net = Net(g)
        t = launch(galaxy, g, net)
        Adnek.trackScreen("Skew")
        Adnek.flush()
        assertSent(net, t)

        // 6. A third phone: a batch with events the collector rejects (as an older SDK might have queued them).
        val pixel7 = Phone("Pixel 7", "14")
        val p7 = pixel7.ctx("1.3.0", "50")
        net = Net(p7)
        t = launch(pixel7, p7, net)
        Adnek.trackScreen("Batch OK")
        val now = pixel7.clock()
        t.queue.add("""{"site":$site,"type":"exception","url":"app://com.example.shop/batch-ok","ts":$now,"vid":"${t.visitorId}"}""", now)
        t.queue.add("""{"site":$site,"type":"bogus","ts":$now}""", now)
        t.queue.add("""{"site":$site,"type":"pageview","url":123,"ts":$now}""", now)
        Adnek.trackScreen("Batch OK 2")
        Adnek.flush()
        assertEquals(listOf(400, 202), net.statuses)
        assertEquals(0, t.queue.size)
        assertEquals(listOf(6, 3), net.bodies.map { JSONArray(it).length() }) // install, ok, 3 bad, ok 2 → 3 resent

        assertEquals(emptyList<String>(), warnings)
    }

    @Test fun lostResponseIsCountedOnce() {
        val phone = Phone("Pixel 6", "13")
        val ctx = phone.ctx("1.3.0", "50")
        val net = Net(ctx)
        val t = launch(phone, ctx, net)
        Adnek.trackScreen("Resend Fast")
        net.loseNextResponse = true
        Adnek.flush()
        assertEquals(2, t.queue.size) // install + screen kept
        Adnek.flush()
        assertEquals(0, t.queue.size)

        Adnek.trackScreen("Resend Slow")
        net.loseNextResponse = true
        Adnek.flush()
        assertEquals(1, t.queue.size)
        Thread.sleep(35_000) // past the collector's in-memory duplicate window
        Adnek.flush()
        assertEquals(0, t.queue.size)
        val bodies = net.bodies.map { JSONArray(it) }
        assertEquals(bodies[0].getJSONObject(1).getString("eid"), bodies[1].getJSONObject(1).getString("eid"))
        assertEquals(bodies[2].getJSONObject(0).getString("eid"), bodies[3].getJSONObject(0).getString("eid"))
        assertTrue(net.statuses.all { it == 202 })
    }

    @Test fun rateLimitIsHonoured() {
        val phone = Phone("Pixel Tablet", "14")
        val ctx = phone.ctx("1.3.0", "50")
        val net = Net(ctx).apply { online = false }
        val t = launch(phone, ctx, net)
        Adnek.trackScreen("Burst")
        repeat(400) { Adnek.trackEvent("burst_item") }
        net.online = true
        val start = System.currentTimeMillis()
        while (t.queue.size > 0 && System.currentTimeMillis() - start < 60_000) {
            Adnek.flush()
            Thread.sleep(200)
        }
        assertEquals(0, t.queue.size)
        println("statuses ${net.statuses}")
        assertTrue("no 429 in ${net.statuses}", 429 in net.statuses)
    }
}
