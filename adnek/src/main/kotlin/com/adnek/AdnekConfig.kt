package com.adnek

/** Settings for [Adnek.init]. */
public class AdnekConfig @JvmOverloads constructor(
    /**
     * Origin of your adnek instance, e.g. `https://analytics.example.com`. Events go to `<endpoint>/api/event`. Must
     * be HTTPS; plain HTTP is allowed in debuggable apps for `localhost`, `127.0.0.1` and `10.0.2.2` (emulator) only.
     */
    public val endpoint: String,
    /** The app's site id in adnek. */
    public val siteId: Int,
    /**
     * Host of the screen URLs (`app://<appId>/<path>`); defaults to the package name. It must be one of the site's
     * hosts in adnek.
     */
    public val appId: String? = null,
    /** Tracks a screen view when another activity comes to the front (its class name without `Activity`). */
    public val trackActivities: Boolean = false,
    /**
     * Reports uncaught exceptions as fatal `exception` events (written to disk at the crash, sent at the next launch).
     * The previous default handler keeps running, so other crash reporters still work.
     */
    public val captureCrashes: Boolean = true,
    /** Logs every queued event and every response to Logcat (tag `adnek`). */
    public val debug: Boolean = false,
    /** Logs events instead of queueing and sending them. */
    public val dryRun: Boolean = false,
)

/** A product in an ecommerce event: the viewed product, a cart line or an order line. */
public class AdnekItem @JvmOverloads constructor(
    /** Product id, 1–100 characters. */
    public val sku: String,
    /** Product name, at most 200 characters. */
    public val name: String? = null,
    /** Product category, at most 200 characters. */
    public val category: String? = null,
    /** Unit price in the site currency, 0 to 10^12. */
    public val price: Double? = null,
    /** Quantity, 1 to 1,000,000 (default 1). Ignored for product views. */
    public val quantity: Int? = null,
)
