package com.adnek

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The public API's validation, with a tracker installed and tasks run inline. */
class AdnekTest {
    private val warnings = mutableListOf<String>()
    private lateinit var tracker: Tracker

    @Before fun setUp() {
        tracker = Tracker(1, AppContext("com.example.shop", version = "1.0"), tempDir().let { d -> { d } }, FakeTransport(), {}, {})
        tracker.start()
        tracker.flush(force = true) // sends app_install, so the queue holds only what a test tracks
        Adnek.warn = { warnings += it }
        Adnek.install(tracker) { it.run() }
    }

    @After fun tearDown() = Adnek.install(null, null)

    private fun last() = JSONObject(tracker.queue.entries.last().json)

    @Test fun screen() {
        Adnek.trackScreen("Order History")
        assertEquals("app://com.example.shop/order-history", last().getString("url"))
        Adnek.trackScreen("Payment", path = "Checkout/Payment")
        assertEquals("app://com.example.shop/checkout/payment", last().getString("url"))
        assertEquals("Payment", last().getString("title"))
        Adnek.trackScreen("  ")
        assertEquals(2, tracker.queue.size)
    }

    @Test fun eventAndGoal() {
        Adnek.trackEvent("signup", 2.5, mapOf("plan" to "pro", "bad key" to 1))
        assertEquals("""{"plan":"pro"}""", last().getJSONObject("props").toString())
        assertEquals(2.5, last().getDouble("value"), 0.0)
        Adnek.trackEvent("nan", Double.NaN)
        assertFalse(last().has("value"))
        Adnek.trackGoal(3, 10.0)
        assertEquals("goal:3", last().getString("name"))
        Adnek.trackEvent(" ")
        Adnek.trackGoal(0)
        Adnek.trackGoal(1, -1.0)
        assertEquals(3, tracker.queue.size)
        assertEquals(3, warnings.size)
    }

    @Test fun searchLinksAndContent() {
        Adnek.trackSearch("red mug", "Kitchen", 0)
        assertEquals("""{"search":"red mug","search_cat":"Kitchen","search_count":"0"}""", last().getJSONObject("props").toString().let { sortJson(it) })
        Adnek.trackOutlink("https://example.org/")
        assertEquals("outlink", last().getString("type"))
        Adnek.trackDownload("not a url")
        Adnek.trackContentImpression("Hero", piece = "sale.png")
        assertEquals("Hero", last().getJSONObject("props").getString("content_name"))
        assertFalse(last().getJSONObject("props").has("content_target"))
        assertEquals(3, tracker.queue.size)
    }

    @Test fun ecommerce() {
        val mug = AdnekItem("MUG-01", name = "Mug", price = 14.9, quantity = 2)
        Adnek.trackProductView(mug)
        assertFalse(last().getJSONArray("items").getJSONObject(0).has("quantity"))
        Adnek.trackCartUpdate(listOf(mug), total = 29.8)
        assertEquals(29.8, last().getDouble("revenue"), 0.0)
        Adnek.trackOrder("A-1", 34.7, listOf(mug), tax = 4.76, currency = "EUR")
        last().let {
            assertEquals("order", it.getString("type"))
            assertEquals("A-1", it.getString("order_id"))
            assertEquals(2, it.getJSONArray("items").getJSONObject(0).getInt("quantity"))
            assertFalse(it.has("shipping"))
        }
        Adnek.trackOrder("A-2", 1.0, currency = "eur")
        Adnek.trackOrder("A-3", 1.0, listOf(AdnekItem("X", quantity = 0)))
        Adnek.trackOrder("", 1.0)
        Adnek.trackCartUpdate(List(101) { mug }, 1.0)
        Adnek.trackProductView(AdnekItem(" "))
        assertEquals(3, tracker.queue.size)
        assertEquals(5, warnings.size)
    }

    @Test fun deepLinkCampaignGoesToTheNextScreen() {
        Adnek.trackDeepLink("https://example.com/sale?id=1&utm_campaign=xmas")
        Adnek.trackScreen("Sale")
        assertEquals("app://com.example.shop/sale?utm_campaign=xmas", last().getString("url"))
    }

    @Test fun handledException() {
        Adnek.trackException(IllegalArgumentException("bad"))
        assertEquals("java.lang.IllegalArgumentException", last().getString("name"))
        assertEquals("0", last().getJSONObject("props").getString("fatal"))
    }

    @Test fun userIdIsTrimmedAndCut() {
        Adnek.setConsent(true)
        Adnek.setUserId("  " + "u".repeat(300))
        Adnek.trackEvent("x")
        assertEquals(200, last().getString("uid").length)
        Adnek.setUserId(" ")
        Adnek.trackEvent("y")
        assertFalse(last().has("uid"))
    }


    @Test fun dimensionsGoWithEveryLaterEventUntilCleared() {
        Adnek.setDimension("plan", " pro ")
        Adnek.setDimension("bad key", "x")
        Adnek.trackScreen("Home")
        assertEquals("pro", last().getJSONObject("props").getString("plan"))
        Adnek.trackEvent("signup", props = mapOf("plan" to "trial", "step" to 2))
        assertEquals("""{"plan":"trial","step":"2"}""", sortJson(last().getJSONObject("props").toString())) // own props win
        Adnek.trackEvent("many", props = (1..30).associate { "k$it" to it })
        assertFalse(last().getJSONObject("props").has("plan")) // at most 30 props
        Adnek.setDimension("plan", null)
        Adnek.trackEvent("after")
        assertFalse(last().has("props"))
        assertEquals(1, warnings.size)
    }

    @Test fun webViewUrlCarriesTheConsentedIdOnly() {
        assertEquals("https://shop.example/a?x=1#top", Adnek.webViewUrl("https://shop.example/a?x=1&adnek_xd=old#top"))
        Adnek.setConsent(true)
        val url = Adnek.webViewUrl("https://shop.example/a?x=1#top")
        assertTrue(url, Regex("^https://shop\\.example/a\\?x=1&adnek_xd=${tracker.visitorId}\\.[0-9a-z]+#top$").matches(url))
        assertEquals("mailto:a@example.com", Adnek.webViewUrl("mailto:a@example.com"))
        Adnek.setOptOut(true)
        assertEquals("https://shop.example/", Adnek.webViewUrl("https://shop.example/"))
    }

    @Test fun consentAndOptOutGetters() {
        assertFalse(Adnek.hasConsent)
        assertFalse(Adnek.isOptedOut)
        Adnek.install(tracker) {} // the worker has not applied the calls yet: the getters still see them
        Adnek.setConsent(true)
        Adnek.setOptOut(true)
        assertTrue(Adnek.hasConsent)
        assertTrue(Adnek.isOptedOut)
        Adnek.setOptOut(false)
        assertFalse(Adnek.isOptedOut)

        val dir = tempDir()
        Tracker(1, AppContext("com.example.shop", version = "1.0"), { dir }, FakeTransport(), {}, {}).run {
            start()
            setConsent(true)
            setOptOut(true)
        }
        val next = Tracker(1, AppContext("com.example.shop", version = "1.0"), { dir }, FakeTransport(), {}, {})
        Adnek.install(next) { it.run() }
        Thread { Thread.sleep(100); next.start() }.start() // right after init the getters wait for the stored state
        assertTrue(Adnek.hasConsent)
        assertTrue(Adnek.isOptedOut)

        Adnek.install(null, null)
        assertFalse(Adnek.hasConsent)
        assertFalse(Adnek.isOptedOut)
    }

    @Test fun callsBeforeInitAreDroppedWithAWarning() {
        Adnek.install(null, null)
        Adnek.trackEvent("x")
        assertTrue(warnings.single().contains("Adnek.init"))
    }

    private fun sortJson(s: String) = JSONObject(s).let { o -> o.keys().asSequence().sorted().joinToString(",", "{", "}") { "\"$it\":\"${o.get(it)}\"" } }
}
