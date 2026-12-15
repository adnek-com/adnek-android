package com.adnek

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * adnek app analytics. Call [init] once in `Application.onCreate`, then track from anywhere; every call returns at
 * once and does its work on a background thread.
 *
 * Privacy by default: without [setConsent] the visitor id is random per app launch; it is never written to the state
 * file, only into the queued events that carry it until they are sent. Nothing is tracked after [setOptOut]. Invalid
 * calls (empty names, bad amounts) are dropped and logged as warnings; the SDK never throws into the app after [init].
 *
 * The SDK runs in the app's main process only: in other processes of a multi-process app (`android:process`) [init]
 * and every other call do nothing.
 */
public object Adnek {
    private const val TAG = "adnek"
    private const val FLUSH_INTERVAL_S = 30L

    /** Runs a task on the worker thread; null until [init]. */
    @Volatile private var runner: ((Runnable) -> Unit)? = null

    /** Set by [init] before any work starts, so the crash handler sees it from the first moment. */
    @Volatile private var tracker: Tracker? = null

    /** [init] ran in a process other than the main one: every call is a no-op. */
    @Volatile private var otherProcess = false

    internal var warn: (String) -> Unit = { Log.w(TAG, it) }
    internal var clock: () -> Long = System::currentTimeMillis

    /**
     * Starts the SDK. Call once, in `Application.onCreate`; later calls are ignored, and so are calls in a process
     * other than the app's main process. Throws an [IllegalArgumentException] for an endpoint that is not HTTPS (see
     * [AdnekConfig.endpoint]).
     */
    @JvmStatic
    @Synchronized
    public fun init(context: Context, config: AdnekConfig) {
        if (runner != null || otherProcess) return warn("Adnek.init was called before; ignored")
        val app = context.applicationContext
        val log: (String) -> Unit = if (config.debug || config.dryRun) { m -> Log.d(TAG, m) } else { _ -> }
        // The processes of an app share the SDK's files: two writers would corrupt the queue and send it twice.
        val process = processName(app)
        if (!isMainProcess(process, app.applicationInfo.processName ?: app.packageName)) {
            otherProcess = true
            return log("process $process is not the app's main process: adnek does nothing here")
        }
        val debuggable = (app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        val url = eventUrl(config.endpoint, allowLocalHttp = debuggable)
        val ctx = loadContext(app, config.appId)

        val executor = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "adnek").apply { isDaemon = true } }
        var retry: ScheduledFuture<*>? = null // worker thread only
        val scheduleRetry: (Long) -> Unit = { delay ->
            retry?.cancel(false)
            retry = executor.schedule(safely { tracker?.flush(force = true) }, delay, TimeUnit.MILLISECONDS)
        }
        val dir = { File(app.noBackupFilesDir, "adnek") }
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val t = Tracker(config.siteId, ctx, dir, HttpTransport(url, ctx.userAgent), scheduleRetry, log, config.dryRun, networkType = { networkType(cm) })
        begin(t, executor, config.captureCrashes)
        // After start (same worker): on the first launch the install event gets the Play install referrer, if the app
        // ships the Install Referrer library (PlayReferrer).
        executor.execute(safely { if (t.firstLaunch) PlayReferrer.read(app) { ref -> post { it.installReferrer(ref) } } })
        executor.scheduleWithFixedDelay(safely { tracker?.flush(force = false) }, FLUSH_INTERVAL_S, FLUSH_INTERVAL_S, TimeUnit.SECONDS)
        (app as? Application)?.registerActivityLifecycleCallbacks(Lifecycle(config.trackActivities))
        // Some devices throw (SecurityException on Android 11, too many callbacks): then only the timer sends.
        runCatching {
            val request = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
            cm?.registerNetworkCallback(request, NetworkWatch())
        }
    }

    /** The default network's transport: `wifi`, `cellular`, `ethernet`, `other` or `offline`; "" if unreadable. */
    internal fun networkType(cm: ConnectivityManager?): String {
        cm ?: return ""
        return runCatching {
            val caps = cm.activeNetwork?.let(cm::getNetworkCapabilities) ?: return@runCatching "offline"
            when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                else -> "other"
            }
        }.getOrDefault("")
    }

    /**
     * Wires [t] up: it is installed at once, so the crash handler reports crashes from here on, also while the worker
     * still loads the files or sends the backlog of earlier launches (a task of its own, after [Tracker.start]).
     */
    internal fun begin(t: Tracker, executor: Executor, captureCrashes: Boolean) {
        tracker = t
        executor.execute(safely(t::start))
        executor.execute(safely(t::sendBacklog))
        runner = { executor.execute(safely(it::run)) }
        if (captureCrashes) captureCrashes()
    }

    // --- privacy ---

    /**
     * `true` stores a random install id on the device and sends it with `consent: true`, so visits of later launches
     * are linked. `false` deletes the id and rewrites the queue file at once: queued events lose the install id, the
     * user id and the consent flag and carry the per-launch id instead.
     */
    @JvmStatic
    public fun setConsent(granted: Boolean) {
        tracker?.consentChoice = granted
        post { it.setConsent(granted) }
    }

    /**
     * `true` stops tracking and deletes queued events; persisted until called with `false`. Takes effect at once: a
     * send in progress stops after its current request.
     */
    @JvmStatic
    public fun setOptOut(optOut: Boolean) {
        tracker?.optOutChoice = optOut
        if (optOut) tracker?.optedOut = true // not behind a running send on the worker
        post { it.setOptOut(optOut) }
    }

    /**
     * Whether the user consented ([setConsent]; a stored install id is used); `false` before [init]. Reflects a
     * [setConsent] at once; right after [init] it waits until the stored state is read (milliseconds, at most 1 s).
     */
    @JvmStatic
    @get:JvmName("hasConsent")
    public val hasConsent: Boolean get() = tracker?.consentNow() ?: false

    /** Whether the user opted out ([setOptOut]; persisted); `false` before [init]. Like [hasConsent]. */
    @JvmStatic
    public val isOptedOut: Boolean get() = tracker?.optOutNow() ?: false

    /**
     * The signed-in user's id (at most 200 characters), `null` after sign-out. Sent only with consent: then it is in the
     * events queued on the device until they are sent (and removed from them when consent is withdrawn); otherwise it
     * is held in memory only. adnek stores a keyed hash of it, never the id.
     */
    @JvmStatic
    public fun setUserId(userId: String?) {
        val id = userId?.trim()?.ifEmpty { null }?.let { clip(it, MAX_USER_ID) }
        post { it.setUserId(id) }
    }

    /**
     * A custom dimension: every event queued after this call carries the prop [key] = [value] (at most 256
     * characters) until it is set again, or removed with `null`. Name the key in adnek under Settings › Custom
     * dimensions: scope *action* reports each event's value, scope *visit* the visit's first value. [key]:
     * `[A-Za-z0-9_.-]{1,64}`. Held in memory only; an event's own props win over a dimension with the same key, and
     * an event carries at most 30 props.
     */
    @JvmStatic
    public fun setDimension(key: String, value: String?) {
        if (!isPropKey(key)) return warn("setDimension needs a key of 1-64 letters, digits, _ . or -")
        val v = value?.trim()?.ifEmpty { null }?.let { clip(it, MAX_PROP_VALUE) }
        post { it.setDimension(key, v) }
    }

    /**
     * [url] for a web page in a WebView, with the app's visitor id in the parameter `adnek_xd`, so the page's adnek
     * tracker continues this visitor (the web tracker's cross-domain hand-off). Only with [setConsent]: otherwise,
     * after [setOptOut], before [init] has read its state, or for a URL that is not http(s), [url] comes back without
     * the parameter. The id is valid for 2 minutes, so call this right before loading the page; the page needs
     * `data-cross-domain` and the visitor's consent there too.
     */
    @JvmStatic
    public fun webViewUrl(url: String): String = tracker?.webViewUrl(url, clock()) ?: url

    // --- tracking ---

    /**
     * A screen view: a pageview of `app://<appId>/<path>` titled [name]. [path] defaults to [name] as a slug
     * (`"Order History"` → `order-history`). The first screen after [trackDeepLink] carries its campaign parameters.
     */
    @JvmStatic
    @JvmOverloads
    public fun trackScreen(name: String, path: String? = null) {
        val slug = slugPath(path ?: name)
        if (name.isBlank() && slug.isEmpty()) return warn("trackScreen needs a name")
        val ts = clock()
        post { it.screen(name.trim(), slug, ts) }
    }

    /**
     * A custom event: [name] 1–200 characters, an optional numeric [value] and up to 30 [props] (keys
     * `[A-Za-z0-9_.-]{1,64}`, values as strings of at most 256 characters; invalid props are dropped).
     */
    @JvmStatic
    @JvmOverloads
    public fun trackEvent(name: String, value: Double? = null, props: Map<String, Any?>? = null) {
        val n = name.trim()
        if (n.isEmpty()) return warn("trackEvent needs a name")
        track("event", JSONObject().put("name", clip(n, MAX_NAME)).put("value", value?.takeIf { it.isFinite() }).put("props", cleanProps(props)?.toJson()))
    }

    /** A manual goal conversion (goal type "manual" in adnek) with optional [revenue] in the site currency. */
    @JvmStatic
    @JvmOverloads
    public fun trackGoal(goalId: Int, revenue: Double? = null) {
        if (goalId <= 0) return warn("trackGoal needs a positive goal id")
        if (revenue != null && !isMoney(revenue)) return warn("goal revenue must be 0 to 10^12")
        track("event", JSONObject().put("name", "goal:$goalId").put("value", revenue))
    }

    /** An in-app search; [count] = number of results (0 shows under "No results"). */
    @JvmStatic
    @JvmOverloads
    public fun trackSearch(keyword: String, category: String? = null, count: Int? = null) {
        val k = keyword.trim()
        if (k.isEmpty()) return warn("trackSearch needs a keyword")
        val props = JSONObject()
            .put("search", clip(k, MAX_PROP_VALUE))
            .put("search_cat", category?.trim()?.ifEmpty { null }?.let { clip(it, MAX_PROP_VALUE) })
            .put("search_count", count?.takeIf { it >= 0 }?.toString())
        track("search", JSONObject().put("props", props))
    }

    /** A link that leaves the app ([url]: absolute http(s) URL). */
    @JvmStatic
    public fun trackOutlink(url: String): Unit = link("outlink", url)

    /** A file download ([url]: absolute http(s) URL). */
    @JvmStatic
    public fun trackDownload(url: String): Unit = link("download", url)

    /** A content block was shown ([name] required; [piece] e.g. the banner image, [target] e.g. the link). */
    @JvmStatic
    @JvmOverloads
    public fun trackContentImpression(name: String, piece: String? = null, target: String? = null): Unit =
        content("content_impression", name, piece, target)

    /** A content block was tapped. */
    @JvmStatic
    @JvmOverloads
    public fun trackContentInteraction(name: String, piece: String? = null, target: String? = null): Unit =
        content("content_interaction", name, piece, target)

    /** A product detail view. */
    @JvmStatic
    public fun trackProductView(item: AdnekItem) {
        val it = item(item, view = true) ?: return
        track("product_view", JSONObject().put("items", JSONArray().put(it)))
    }

    /** The whole cart after a change (not the change), with its [total]. */
    @JvmStatic
    public fun trackCartUpdate(items: List<AdnekItem>, total: Double) {
        val its = items(items) ?: return
        if (!isMoney(total)) return warn("cart total must be 0 to 10^12")
        track("cart_update", JSONObject().put("items", its).put("revenue", total))
    }

    /**
     * An order, once per [orderId]. [revenue] is the grand total; [currency] (ISO 4217) defaults to the site currency
     * and must match it.
     */
    @JvmStatic
    @JvmOverloads
    public fun trackOrder(
        orderId: String,
        revenue: Double,
        items: List<AdnekItem> = emptyList(),
        subtotal: Double? = null,
        tax: Double? = null,
        shipping: Double? = null,
        discount: Double? = null,
        currency: String? = null,
    ) {
        val id = orderId.trim()
        if (id.isEmpty() || id.codePointCount(0, id.length) > MAX_ORDER_ID) return warn("orderId must be 1-$MAX_ORDER_ID characters")
        val money = linkedMapOf("revenue" to revenue, "subtotal" to subtotal, "tax" to tax, "shipping" to shipping, "discount" to discount)
        for ((k, v) in money) if (v != null && !isMoney(v)) return warn("order $k must be 0 to 10^12")
        if (currency != null && !isCurrency(currency)) return warn("currency must be an ISO 4217 code such as EUR")
        val its = items(items) ?: return
        val fields = JSONObject().put("order_id", id).put("currency", currency).put("items", its)
        money.forEach { (k, v) -> fields.put(k, v) }
        track("order", fields)
    }

    /**
     * Remembers the campaign parameters (`utm_*`, `mtm_*`, `pk_*`) of a link that opened the app; the next [trackScreen]
     * carries them, so the visit is attributed to the campaign. Other parameters are never sent.
     */
    @JvmStatic
    public fun trackDeepLink(uri: Uri): Unit = trackDeepLink(uri.toString())

    /** [trackDeepLink] for a link as a string. */
    @JvmStatic
    public fun trackDeepLink(uri: String) {
        val q = campaignQuery(uri) ?: return
        post { it.deepLink(q) }
    }

    /**
     * A handled (or, with [fatal], unhandled) exception: its class, its message (at most 256 characters) and its stack
     * trace with causes (at most 16 KiB). E-mail addresses and runs of 7 or more digits are replaced before queueing.
     * A fatal exception is sent right away. At most 5 exceptions of one class per minute are kept, the rest dropped.
     */
    @JvmStatic
    @JvmOverloads
    public fun trackException(throwable: Throwable, fatal: Boolean = false) {
        val ts = clock()
        post { it.exception(throwable, fatal, ts) } // the stack is built on the worker: nothing here can throw
    }

    /** Sends queued events now, ignoring a running backoff (but not a rate limit the server asked for). */
    @JvmStatic
    public fun flush(): Unit = post { it.flush(force = true) }

    // --- internals ---

    /** Installs a tracker and a runner (tests run tasks inline). */
    internal fun install(t: Tracker?, run: ((Runnable) -> Unit)?) {
        tracker = t
        runner = run
        otherProcess = false
    }

    private fun post(task: (Tracker) -> Unit) {
        val run = runner ?: return if (otherProcess) Unit else warn("call Adnek.init(context, AdnekConfig(...)) first")
        run(Runnable { tracker?.let(task) })
    }

    /** False only for a known process name that is not the main process's (unknown: assume the main process). */
    internal fun isMainProcess(process: String?, mainProcess: String): Boolean = process == null || process == mainProcess

    private fun processName(app: Context): String? = runCatching {
        if (Build.VERSION.SDK_INT >= 28) {
            Application.getProcessName()
        } else {
            val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            am.runningAppProcesses?.firstOrNull { it.pid == Process.myPid() }?.processName
        }
    }.getOrNull()

    private fun track(type: String, fields: JSONObject) {
        val ts = clock()
        post { it.track(type, fields, ts) }
    }

    private fun link(type: String, url: String) {
        if (!isHttpUrl(url)) return warn("$type needs an absolute http(s) URL of at most $MAX_URL characters")
        track(type, JSONObject().put("name", url))
    }

    private fun content(type: String, name: String, piece: String?, target: String?) {
        val n = name.trim()
        if (n.isEmpty()) return warn("$type needs a name")
        val props = cleanProps(mapOf("content_name" to n, "content_piece" to piece, "content_target" to target))
        track(type, JSONObject().put("props", props?.toJson()))
    }

    private fun items(items: List<AdnekItem>): JSONArray? {
        if (items.size > MAX_ITEMS) return warn("at most $MAX_ITEMS items").let { null }
        val out = JSONArray()
        for (i in items) out.put(item(i, view = false) ?: return null)
        return out
    }

    private fun item(i: AdnekItem, view: Boolean): JSONObject? {
        val sku = i.sku.trim()
        val fail = when {
            sku.isEmpty() || sku.codePointCount(0, sku.length) > MAX_SKU -> "item sku must be 1-$MAX_SKU characters"
            i.price != null && !isMoney(i.price) -> "item price must be 0 to 10^12"
            !view && i.quantity != null && i.quantity !in 1..MAX_QUANTITY -> "item quantity must be 1-$MAX_QUANTITY"
            else -> null
        }
        if (fail != null) return warn(fail).let { null }
        return JSONObject()
            .put("sku", sku)
            .put("name", i.name?.trim()?.ifEmpty { null }?.let { clip(it, MAX_NAME) })
            .put("category", i.category?.trim()?.ifEmpty { null }?.let { clip(it, MAX_NAME) })
            .put("price", i.price)
            .put("quantity", if (view) null else i.quantity)
    }

    /** The task, with exceptions logged instead of killing the worker thread (or the app). */
    private fun safely(task: () -> Unit) = Runnable {
        try {
            task()
        } catch (e: Exception) {
            warn("internal error: $e")
        }
    }

    /**
     * Chains the default uncaught exception handler: the crash is written to disk synchronously, then the previous
     * handler runs (on Android it ends the process, or hands over to another crash reporter).
     */
    private fun captureCrashes() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            tracker?.persistCrash(error)
            previous?.uncaughtException(thread, error)
        }
    }

    /** Reads the app and device context. Never throws: what cannot be read stays empty. */
    private fun loadContext(app: Context, appId: String?): AppContext {
        val pm = app.packageManager
        val info = runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                pm.getPackageInfo(app.packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(app.packageName, 0)
            }
        }.getOrNull()
        val build = when {
            info == null -> ""
            Build.VERSION.SDK_INT >= 28 -> info.longVersionCode.toString()
            else -> @Suppress("DEPRECATION") info.versionCode.toString()
        }
        val dm = app.resources.displayMetrics
        val screen = if (dm.density > 0) "${(dm.widthPixels / dm.density).roundToInt()}x${(dm.heightPixels / dm.density).roundToInt()}" else ""
        val deviceType = when {
            pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK) -> "tv"
            app.resources.configuration.smallestScreenWidthDp >= 600 -> "tablet"
            else -> "mobile"
        }
        return AppContext(
            appId = (appId ?: app.packageName).lowercase(Locale.ROOT),
            version = info?.versionName.orEmpty(),
            build = build,
            osVersion = Build.VERSION.RELEASE.orEmpty(),
            device = Build.MODEL.orEmpty(),
            deviceType = deviceType,
            screen = screen,
            lang = clip(Locale.getDefault().toLanguageTag(), 35),
        )
    }

    /**
     * Sends the queue, ignoring a running backoff, when the device gets a network after it had none (also once when
     * registered while online: a no-op behind the backlog send).
     */
    internal class NetworkWatch : ConnectivityManager.NetworkCallback() {
        private val up = HashSet<Any>()

        override fun onAvailable(network: Network) = changed(network, available = true)

        override fun onLost(network: Network) = changed(network, available = false)

        @Synchronized
        fun changed(network: Any, available: Boolean) {
            if (!available) {
                up -= network
            } else if (up.add(network) && up.size == 1) {
                post { it.sendBacklog(force = true) }
            }
        }
    }

    /** Flushes when the app goes to the background; optionally tracks activities as screens. */
    internal class Lifecycle(private val trackActivities: Boolean) : Application.ActivityLifecycleCallbacks {
        private var started = 0
        private var lastActivity: String? = null

        override fun onActivityStarted(activity: Activity) {
            started++
        }

        override fun onActivityStopped(activity: Activity) {
            started--
            if (started <= 0 && !activity.isChangingConfigurations) post { it.flush(force = false) }
        }

        override fun onActivityResumed(activity: Activity) {
            val cls = activity.javaClass
            // Same class again (back from the background, rotation) is no new screen view.
            if (!trackActivities || cls.name == lastActivity) return
            lastActivity = cls.name
            trackScreen(cls.simpleName.removeSuffix("Activity").ifEmpty { cls.simpleName })
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }
}
