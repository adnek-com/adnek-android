package com.adnek

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LimitsTest {
    @Test fun clipCountsCodePoints() {
        assertEquals("ab", clip("abc", 2))
        assertEquals("😀😀", clip("😀😀😀", 2)) // 6 UTF-16 units, 3 code points
        assertEquals("abc", clip("abc", 3))
    }

    @Test fun clipBytesKeepsCodePointsWhole() {
        assertEquals("ab", clipBytes("abc", 2))
        assertEquals("a", clipBytes("aé", 2)) // é is 2 bytes
        assertEquals("aé", clipBytes("aé", 3))
    }

    @Test fun cleanPropsDropsInvalidAndCaps() {
        val p = cleanProps(mapOf("plan" to "pro", "bad key" to "x", "n" to null, "yearly" to true, "long" to "x".repeat(300)))!!
        assertEquals(mapOf("plan" to "pro", "yearly" to "true", "long" to "x".repeat(256)), p)
        assertEquals(30, cleanProps((1..40).associate { "k$it" to it })!!.size)
        assertNull(cleanProps(mapOf("bad key" to 1)))
    }

    @Test fun crossDomainUrl() {
        val now = 1_800_000_000_000L // 1800000000 s = "tro8w0" in base 36
        assertEquals("https://a.example/p?adnek_xd=0123456789abcdef.tro8w0", crossDomainUrl("https://a.example/p", "0123456789abcdef", now))
        assertEquals("http://a.example/?q=1&adnek_xd=0123456789abcdef.tro8w0#f", crossDomainUrl("http://a.example/?adnek_xd=x.1&q=1#f", "0123456789abcdef", now))
        assertEquals("https://a.example/p#f", crossDomainUrl("https://a.example/p?adnek_xd=x.1#f", null, now))
        assertEquals("app://x/y", crossDomainUrl("app://x/y", "0123456789abcdef", now))
    }

    @Test fun slugPath() {
        assertEquals("order-history", slugPath("Order History"))
        assertEquals("products/detail", slugPath("/Products/Detail/"))
        assertEquals("checkout/payment", slugPath("checkout//payment"))
        assertEquals("café_1.2", slugPath("Café_1.2!"))
        assertEquals("product/id", slugPath("product/{id}"))
        assertEquals("", slugPath(" / "))
    }

    @Test fun scrubRemovesEmailsAndLongDigitRuns() {
        assertEquals("user <email> card <num> code 123456", scrub("user jane.doe+x@example.co.uk card 4111111111111111 code 123456"))
        assertEquals("at 0x7f3a1234567 ok", scrub("at 0x7f3a1234567 ok"))
        assertEquals("Foo.kt:42", scrub("Foo.kt:42"))
    }

    @Test fun httpUrl() {
        assertTrue(isHttpUrl("https://example.org/a?b=1"))
        assertFalse(isHttpUrl("ftp://example.org/"))
        assertFalse(isHttpUrl("example.org"))
        assertFalse(isHttpUrl("https://example.org/" + "a".repeat(2048)))
    }

    @Test fun money() {
        assertTrue(isMoney(0.0) && isMoney(1e12))
        assertFalse(isMoney(-1.0) || isMoney(Double.NaN) || isMoney(1e13))
        assertTrue(isCurrency("EUR"))
        assertFalse(isCurrency("eur"))
    }

    @Test fun eventUrlRequiresHttps() {
        assertEquals("https://a.example.com/api/event", eventUrl("https://a.example.com/", false))
        assertEquals("https://a.example.com:8443/adnek/api/event", eventUrl(" https://a.example.com:8443/adnek ", false))
        assertEquals("http://10.0.2.2:8080/api/event", eventUrl("http://10.0.2.2:8080", true))
        assertThrows(IllegalArgumentException::class.java) { eventUrl("http://10.0.2.2:8080", false) }
        assertThrows(IllegalArgumentException::class.java) { eventUrl("http://a.example.com", true) }
        assertThrows(IllegalArgumentException::class.java) { eventUrl("analytics.example.com", true) }
    }

    @Test fun campaignQueryKeepsOnlyCampaignParameters() {
        assertEquals(
            "utm_source=news%20letter&MTM_campaign=x&pk_kwd=y",
            campaignQuery("https://e.com/sale?id=7&utm_source=news%20letter&MTM_campaign=x&pk_kwd=y#top"),
        )
        assertNull(campaignQuery("shop://product/7?id=7"))
        assertNull(campaignQuery("shop://product/7"))
    }

    @Test fun userAgentStartsWithSdkName() {
        val ctx = AppContext(appId = "com.example.shop", version = "2.4.1", osVersion = "15", device = "Pixel (8)")
        assertEquals("adnek-android/$SDK_VERSION (Android 15; Pixel 8) com.example.shop/2.4.1", ctx.userAgent)
        assertEquals("android", ctx.app().getString("platform"))
        assertEquals("android/$SDK_VERSION", ctx.app().getString("sdk"))
        assertFalse(ctx.app().has("build"))
    }

    @Test fun sdkVersionMatchesGradle() {
        assertEquals(System.getProperty("adnek.version"), SDK_VERSION)
    }
}
