package com.adnek

import org.json.JSONObject

/** Version of this SDK (kept equal to VERSION_NAME in gradle.properties by a test). */
internal const val SDK_VERSION = "0.1.1"

/**
 * What the SDK reports about the app and the device: no identifiers, nothing that fingerprints a device beyond what
 * a browser user agent carries.
 */
internal class AppContext(
    val appId: String,
    val version: String = "",
    val build: String = "",
    val osVersion: String = "",
    val device: String = "",
    /** `mobile`, `tablet` or `tv`. */
    val deviceType: String = "",
    /** Screen size in dp (`411x914`) and locale (`de-DE`). */
    val screen: String = "",
    val lang: String = "",
) {
    /** The `app` object of every event (empty values left out). */
    fun app(): JSONObject = JSONObject().apply {
        listOf(
            Triple("version", version, 32),
            Triple("build", build, 32),
            Triple("platform", "android", 32),
            Triple("os", "Android", 32),
            Triple("os_version", osVersion, 32),
            Triple("device", device, 64),
            Triple("device_type", deviceType, 32),
            Triple("sdk", "android/$SDK_VERSION", 32),
        ).forEach { (k, v, max) -> if (v.isNotEmpty()) put(k, clip(v, max)) }
    }

    /**
     * `adnek-android/0.1.1 (Android 15; Pixel 8) com.example.app/1.2.0`, printable ASCII only. The collector's bot
     * filter never drops agents starting with `adnek-`.
     */
    val userAgent: String
        get() {
            fun a(s: String) = s.replace(Regex("[^\\x20-\\x7E]|[()]"), "").trim()
            val inner = listOf(a("Android $osVersion"), a(device)).filter { it.isNotEmpty() }.joinToString("; ")
            return "adnek-android/$SDK_VERSION ($inner) ${a(appId)}/${a(version)}"
        }
}
