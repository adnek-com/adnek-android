// Client-side mirror of the collector's limits (POST /api/event, wire protocol v1): an event that breaks a rule is
// fixed (cut) or dropped here, so one bad event never gets a whole batch rejected.
package com.adnek

import org.json.JSONObject
import java.net.URI
import java.util.Locale

internal const val MAX_BATCH_EVENTS = 50
internal const val MAX_BATCH_BYTES = 60 * 1024 // the collector rejects bodies over 64 KiB; room for `sent` and commas
internal const val MAX_URL = 2048
internal const val MAX_TITLE = 512
internal const val MAX_NAME = 200
internal const val MAX_PROPS = 30
internal const val MAX_PROP_VALUE = 256
internal const val MAX_STACK_BYTES = 16 * 1024
internal const val MAX_USER_ID = 200
internal const val MAX_ITEMS = 100
internal const val MAX_SKU = 100
internal const val MAX_ORDER_ID = 100
internal const val MAX_MONEY = 1e12
internal const val MAX_QUANTITY = 1_000_000

private val propKey = Regex("^[A-Za-z0-9_.-]{1,64}$")
private val currency = Regex("^[A-Z]{3}$")
private val slugJunk = Regex("[^\\p{L}\\p{N}._-]+")
private val email = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")

// Digit runs of 7+ (phone, card, account numbers). Not after 0x / abs / virt: addresses in native stack traces are
// needed for symbolication.
private val digits = Regex("(?<!0x)(?<!abs )(?<!virt )\\b\\d{7,}\\b")

/** [s] cut to at most [max] code points (the collector counts code points, not UTF-16 units). */
internal fun clip(s: String, max: Int): String =
    if (s.length <= max || s.codePointCount(0, s.length) <= max) s else s.substring(0, s.offsetByCodePoints(0, max))

internal fun utf8Size(s: String): Int = s.toByteArray(Charsets.UTF_8).size

/** An event's JSON for the debug log: the user id replaced, so Logcat never shows it. */
internal fun forLog(json: String): String =
    if (!json.contains("\"uid\"")) json else runCatching { JSONObject(json).put("uid", "<uid>").toString() }.getOrDefault("<event>")

/** [s] cut to at most [max] UTF-8 bytes, on a code point boundary. */
internal fun clipBytes(s: String, max: Int): String {
    val b = s.toByteArray(Charsets.UTF_8)
    if (b.size <= max) return s
    var end = max
    while (end > 0 && (b[end].toInt() and 0xC0) == 0x80) end-- // not inside a multi-byte sequence
    return String(b, 0, end, Charsets.UTF_8)
}

/**
 * Props as the collector accepts them: valid keys only, null values dropped, values as strings of at most 256 code
 * points, at most 30 entries. Like the web tracker, an invalid prop is dropped instead of failing the event.
 */
internal fun cleanProps(props: Map<String, Any?>?): Map<String, String>? {
    if (props == null) return null
    val out = LinkedHashMap<String, String>()
    for ((k, v) in props) {
        if (out.size == MAX_PROPS) break
        if (v == null || !propKey.matches(k)) continue
        out[k] = clip(v.toString(), MAX_PROP_VALUE)
    }
    return out.ifEmpty { null }
}

internal fun isPropKey(key: String): Boolean = propKey.matches(key)

/**
 * [url] without an `adnek_xd` query parameter and, with [vid], with `adnek_xd=<vid>.<unix seconds in base 36>`: the
 * web tracker's cross-domain hand-off, which it accepts for 2 minutes. A URL that is not http(s) comes back as is.
 */
internal fun crossDomainUrl(url: String, vid: String?, nowMs: Long): String {
    val scheme = url.substringBefore(':', "").lowercase(Locale.ROOT)
    if (scheme != "http" && scheme != "https") return url
    val base = url.substringBefore('#')
    val fragment = url.substring(base.length)
    val params = base.substringAfter('?', "").split('&').filter { it.isNotEmpty() && it.substringBefore('=') != "adnek_xd" }
    val all = if (vid == null) params else params + "adnek_xd=$vid.${(nowMs / 1000).toString(36)}"
    return base.substringBefore('?') + (if (all.isEmpty()) "" else "?" + all.joinToString("&")) + fragment
}

/**
 * A screen path from a screen name or path: lower case, segments separated by `/`, characters other than letters,
 * digits, `.`, `_` and `-` become `-`. `"/Products/Detail"` → `products/detail`, `"Order History"` → `order-history`.
 */
internal fun slugPath(name: String): String =
    name.lowercase(Locale.ROOT)
        .split('/')
        .map { it.replace(slugJunk, "-").trim('-') }
        .filter { it.isNotEmpty() }
        .joinToString("/")

/** [s] with e-mail addresses and long digit runs replaced. The collector scrubs as well; this keeps them off the wire. */
internal fun scrub(s: String): String = s.replace(email, "<email>").replace(digits, "<num>")

internal fun isHttpUrl(s: String): Boolean {
    if (utf8Size(s) > MAX_URL) return false // the collector counts bytes
    val u = runCatching { URI(s) }.getOrNull() ?: return false
    return (u.scheme == "http" || u.scheme == "https") && !u.host.isNullOrEmpty()
}

/** A valid amount: finite, 0 to 10^12. */
internal fun isMoney(v: Double): Boolean = v.isFinite() && v >= 0 && v <= MAX_MONEY

internal fun isCurrency(s: String): Boolean = currency.matches(s)

/**
 * The campaign parameters (`utm_*`, `mtm_*`, `pk_*`) of a link's query, still encoded, or null when it has none.
 * Other parameters are never sent.
 */
internal fun campaignQuery(uri: String): String? =
    uri.substringBefore('#').substringAfter('?', "").split('&')
        .filter { p -> p.substringBefore('=').lowercase(Locale.ROOT).let { it.startsWith("utm_") || it.startsWith("mtm_") || it.startsWith("pk_") } }
        .joinToString("&")
        .ifEmpty { null }

/**
 * `<endpoint>/api/event`. The endpoint must be an https origin; plain http only for localhost, 127.0.0.1 and 10.0.2.2
 * (Android emulator) when [allowLocalHttp] (debuggable apps).
 */
internal fun eventUrl(endpoint: String, allowLocalHttp: Boolean): String {
    val u = runCatching { URI(endpoint.trim()) }.getOrNull()
    val local = u?.host in setOf("localhost", "127.0.0.1", "10.0.2.2")
    require(u != null && !u.host.isNullOrEmpty() && (u.scheme == "https" || (u.scheme == "http" && local && allowLocalHttp))) {
        "adnek: endpoint must be an https:// origin (http:// only for localhost/10.0.2.2 in debuggable apps): $endpoint"
    }
    val port = if (u.port == -1) "" else ":${u.port}"
    return "${u.scheme}://${u.host}$port${u.rawPath.orEmpty().trimEnd('/')}/api/event"
}

internal fun Map<String, String>.toJson(): JSONObject = JSONObject().also { j -> forEach { (k, v) -> j.put(k, v) } }
