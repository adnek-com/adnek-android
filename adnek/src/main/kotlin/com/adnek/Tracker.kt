package com.adnek

import org.json.JSONObject
import java.io.File
import java.security.SecureRandom
import java.util.Properties
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The SDK's state and event building, free of Android APIs. Every method except [persistCrash] runs on the SDK's
 * single worker thread ([Adnek] posts to it), [start] first, so state needs no locks; fields [persistCrash] reads from
 * a crashing thread are volatile. Constructing it does no I/O, so [Adnek.init] creates it on the calling thread and
 * crashes are captured from then on.
 *
 * Files in the directory [dirOf] returns (app-private, excluded from backups): `queue` (events not sent yet, each with
 * its visitor id and, with consent, the user id), `state` (app version of the last launch, opt-out, install id with
 * consent) and `crash` (a crash written by the crashing thread, queued at the next launch).
 */
internal class Tracker(
    private val siteId: Int,
    private val ctx: AppContext,
    dirOf: () -> File,
    transport: Transport,
    scheduleRetry: (Long) -> Unit,
    private val log: (String) -> Unit,
    private val dryRun: Boolean = false,
    private val clock: () -> Long = System::currentTimeMillis,
    /** The connection now (`wifi`, `cellular`, `ethernet`, `other`, `offline`), "" if unknown; read per event. */
    private val networkType: () -> String = { "" },
) {
    private val dir by lazy(dirOf) // resolving it may touch the disk; first used by start() on the worker
    private val stateFile get() = File(dir, "state")
    private val crashFile get() = File(dir, "crash")
    private val state = Properties()

    lateinit var queue: EventQueue
        private set
    private val dispatcher by lazy { Dispatcher(queue, transport, { optedOut }, scheduleRetry, log, clock) }

    /** Random per launch, not in the state file (queued events carry it until sent): the visitor id without consent. */
    private val launchVid = randomHex()

    @Volatile private var installId: String? = null // set = consent given

    /** Also set directly by [Adnek.setOptOut] on the calling thread, so a send in progress stops after its request. */
    @Volatile var optedOut = false

    @Volatile private var userId: String? = null

    /** Props added to every event ([Adnek.setDimension]); replaced, never mutated, so [persistCrash] reads it safely. */
    @Volatile private var dimensions: Map<String, String> = emptyMap()

    @Volatile private var screenUrl = "app://${ctx.appId}/"

    private var campaign: String? = null // query of the last deep link, for the next screen view

    // Handled exceptions per type in the current minute, see [exception].
    private var exceptionMinute = 0L
    private val exceptionCounts = HashMap<String, Int>()

    /**
     * app_install / app_update of this launch. It waits for the first event and takes its URL (with a deep link's
     * campaign), so the install shares the visit, entry screen and campaign of the first screen instead of opening a
     * visit of its own at `app://<app id>/`. Without an event it goes out with the next flush.
     */
    @Volatile private var launch: Pair<String, JSONObject>? = null
    private var launchTs = 0L

    /** This launch is the first after an install: [Adnek] reads the Play install referrer once ([installReferrer]). */
    var firstLaunch = false
        private set

    val hasConsent: Boolean get() = installId != null

    /** This launch's latest [Adnek.setConsent] and [Adnek.setOptOut], set on the calling thread for the getters. */
    @Volatile var consentChoice: Boolean? = null
    @Volatile var optOutChoice: Boolean? = null

    private val started = CountDownLatch(1)

    /** [Adnek.hasConsent] on any thread: this launch's choice, else the stored state once [start] has read it. */
    fun consentNow(): Boolean = consentChoice ?: started.await(1, TimeUnit.SECONDS).let { hasConsent }

    /** [Adnek.isOptedOut] on any thread, like [consentNow]. */
    fun optOutNow(): Boolean = optOutChoice ?: started.await(1, TimeUnit.SECONDS).let { optedOut }

    /** The visitor id sent now: the install id with consent, else the per-launch id. */
    val visitorId: String get() = installId ?: launchVid

    /**
     * Loads the queue and the stored state, detects an install or update, and queues a crash of the previous launch.
     * Sends nothing: [sendBacklog] is a task of its own.
     */
    fun start() = try { load() } finally { started.countDown() }

    private fun load() {
        queue =EventQueue(File(dir, "queue"))
        runCatching { stateFile.inputStream().use(state::load) }
        optedOut = state.getProperty(OPT_OUT) == "true"
        installId = state.getProperty(INSTALL_ID)

        val prev = state.getProperty(VERSION)
        launchTs = clock()
        firstLaunch = prev == null
        launch = when (prev) {
            null -> "app_install" to JSONObject()
            ctx.version -> null
            else -> "app_update" to JSONObject().put("props", JSONObject().put("prev_version", clip(prev, MAX_PROP_VALUE)))
        }
        if (prev != ctx.version) {
            state.setProperty(VERSION, ctx.version)
            saveState()
        }

        // Moved aside first: a crash written while this runs stays in `crash` for the next launch.
        val prevCrash = File(dir, "crash.prev")
        if (!prevCrash.exists()) crashFile.renameTo(prevCrash)
        if (prevCrash.exists()) {
            runCatching { prevCrash.readLines() }.getOrDefault(emptyList()).forEach { line ->
                runCatching { if (!optedOut) queue.add(line, JSONObject(line).getLong("ts")) }
            }
            prevCrash.delete()
        }
        if (optedOut) queue.clear()
    }

    /**
     * Sends what is queued (what earlier launches left, or after a reconnect with [force]); unlike [flush] the install
     * or update event keeps waiting for the first event.
     */
    fun sendBacklog(force: Boolean = false) {
        if (queue.size > 0 && !dryRun) dispatcher.flush(force)
    }

    // --- privacy ---

    fun setConsent(granted: Boolean) {
        if (granted) {
            val id = installId ?: randomHex()
            installId = id
            state.setProperty(INSTALL_ID, id)
        } else {
            installId = null
            state.remove(INSTALL_ID)
            queue.rewrite(::withoutConsent)
        }
        saveState()
    }

    fun setOptOut(optOut: Boolean) {
        optedOut = optOut
        state.setProperty(OPT_OUT, optOut.toString())
        saveState()
        if (optOut) queue.clear()
    }

    fun setUserId(id: String?) {
        userId = id
    }

    fun setDimension(key: String, value: String?) {
        dimensions = LinkedHashMap(dimensions).apply { if (value == null) remove(key) else put(key, value) }
    }

    /** [url] with the install id as `adnek_xd` (consent only, see [Adnek.webViewUrl]); any thread. */
    fun webViewUrl(url: String, now: Long): String = crossDomainUrl(url, installId.takeUnless { optedOut }, now)

    // --- tracking ---

    /** Queues an event of [type] with [fields] (null values are left out), happened at [ts]. */
    fun track(type: String, fields: JSONObject, ts: Long) {
        if (optedOut) return
        val e = event(type, fields, ts)
        releaseLaunch(e.optString("url"))
        enqueue(e)
    }

    /**
     * A handled exception ([fatal]: sent at once). At most [MAX_EXCEPTIONS_PER_MINUTE] per exception type are kept, so
     * an error in a loop does not flood the queue. Runs on the worker, so building the stack never throws into the app.
     */
    fun exception(error: Throwable, fatal: Boolean, ts: Long) {
        if (optedOut) return
        val type = error.javaClass.name
        if (ts / 60_000 != exceptionMinute) {
            exceptionMinute = ts / 60_000
            exceptionCounts.clear()
        }
        val n = (exceptionCounts[type] ?: 0) + 1
        exceptionCounts[type] = n
        if (n > MAX_EXCEPTIONS_PER_MINUTE) return log("dropped a $type: more than $MAX_EXCEPTIONS_PER_MINUTE this minute")
        track("exception", exceptionFields(error, fatal), ts)
        if (fatal) flush(force = true)
    }

    /** A screen view: remembers the screen for later events and adds a pending deep link campaign. */
    fun screen(title: String, slug: String, ts: Long) {
        if (optedOut) return
        val url = clipBytes("app://${ctx.appId}/$slug", MAX_URL) // the collector counts URL bytes
        screenUrl = url
        val q = campaign
        campaign = null
        val full = if (q == null || utf8Size(url) + utf8Size(q) + 1 > MAX_URL) url else "$url?$q"
        track("pageview", JSONObject().put("url", full).put("title", clip(title, MAX_TITLE)), ts)
    }

    fun deepLink(query: String) {
        campaign = query
    }

    /**
     * The Play install referrer of this install: its campaign parameters go out with the `app_install` event as
     * `props.install_referrer`, from which adnek takes the install's campaign. The install event usually still waits
     * for the first event; if it is already queued, the queue is rewritten. Once sent, it is too late (the referrer
     * then arrived after the first send, which takes 30 seconds or 20 events).
     */
    fun installReferrer(referrer: String?) {
        val q = referrer?.let { campaignQuery("?$it") }?.let { clip(it, MAX_PROP_VALUE) } ?: return
        if (optedOut) return
        val pending = launch
        if (pending != null && pending.first == "app_install") {
            launch = pending.first to pending.second.put("props", JSONObject().put(INSTALL_REFERRER, q))
            return
        }
        queue.rewrite { json ->
            if (!json.contains("\"type\":\"app_install\"")) return@rewrite json
            val e = JSONObject(json)
            e.put("props", (e.optJSONObject("props") ?: JSONObject()).put(INSTALL_REFERRER, q)).toString()
        }
    }

    /** Sends queued events; [force] ignores a running backoff (not a 429's Retry-After). */
    fun flush(force: Boolean) {
        releaseLaunch(null)
        if (!dryRun) dispatcher.flush(force)
    }

    /**
     * Writes an uncaught exception (and a launch event not sent yet) to the crash file, synchronously on the crashing
     * thread; [start] queues it at the next launch. Must not throw.
     */
    fun persistCrash(error: Throwable) {
        if (optedOut) return
        runCatching {
            val lines = StringBuilder()
            launch?.let { (type, fields) ->
                launch = null
                lines.append(event(type, fields, launchTs)).append('\n')
            }
            val e = event("exception", exceptionFields(error, fatal = true), clock())
            if (dryRun) return log("dry run, crash: ${forLog(e.toString())}")
            lines.append(e).append('\n')
            writeAtomically(crashFile, lines.toString())
        }
    }

    // --- internals ---

    private fun releaseLaunch(url: String?) {
        val (type, fields) = launch ?: return
        launch = null
        if (optedOut) return
        enqueue(event(type, fields.put("url", url), launchTs))
    }

    private fun event(type: String, fields: JSONObject, ts: Long): JSONObject {
        val consent = installId != null
        val e = JSONObject()
            .put("site", siteId)
            .put("type", type)
            .put("url", screenUrl)
        fields.keys().forEach { e.put(it, fields.get(it)) }
        val dims = dimensions
        if (dims.isNotEmpty()) {
            val props = JSONObject(fields.optJSONObject("props")?.toString() ?: "{}") // a copy: fields may be reused
            for ((k, v) in dims) if (props.length() < MAX_PROPS && !props.has(k)) props.put(k, v)
            e.put("props", props)
        }
        e.put("ts", ts)
            .put("eid", UUID.randomUUID().toString()) // kept with the queued event: a retry sends the same id
            .put("vid", visitorId)
        if (consent) e.put("consent", true).put("uid", userId)
        e.put("app", ctx.app().apply { networkType().takeIf { it.isNotEmpty() }?.let { put("network_type", it) } })
        if (ctx.screen.isNotEmpty()) e.put("screen", ctx.screen)
        if (ctx.lang.isNotEmpty()) e.put("lang", ctx.lang)
        return e
    }

    private fun enqueue(e: JSONObject) {
        val json = e.toString()
        if (dryRun) return log("dry run: ${forLog(json)}")
        log("queued: ${forLog(json)}")
        queue.add(json, e.getLong("ts"))
        if (queue.size >= FLUSH_AT) dispatcher.flush()
    }

    /** A queued event without install id, user id and consent flag, with the per-launch id (consent revoked). */
    private fun withoutConsent(json: String): String {
        if (!json.contains("\"consent\":true")) return json
        val e = JSONObject(json)
        e.remove("consent")
        e.remove("uid")
        return e.put("vid", launchVid).toString()
    }

    private fun saveState() {
        runCatching {
            val out = java.io.StringWriter()
            state.store(out, null)
            writeAtomically(stateFile, out.toString())
        }
    }

    companion object {
        /** Queued events are sent as soon as this many are waiting (and every 30 s, see [Adnek]). */
        const val FLUSH_AT = 20

        const val MAX_EXCEPTIONS_PER_MINUTE = 5

        private const val VERSION = "version"
        private const val OPT_OUT = "optout"
        private const val INSTALL_ID = "vid"
        private const val INSTALL_REFERRER = "install_referrer"
        private val secure = SecureRandom()

        /** 16 lowercase hex characters, cryptographically random. */
        fun randomHex(): String = ByteArray(8).also(secure::nextBytes).joinToString("") { Integer.toHexString((it.toInt() and 0xff) or 0x100).substring(1) }

        /** The fields of an `exception` event: type, scrubbed message (≤ 256) and stack (≤ 16 KiB). */
        fun exceptionFields(error: Throwable, fatal: Boolean): JSONObject {
            val stack = clipBytes(scrub(error.stackTraceToString()), MAX_STACK_BYTES)
            val message = clip(scrub(error.message.orEmpty()), MAX_PROP_VALUE)
            val props = JSONObject().put("message", message.ifEmpty { null }).put("fatal", if (fatal) "1" else "0")
            return JSONObject()
                .put("name", clip(error.javaClass.name, MAX_NAME))
                .put("props", props)
                .put("stack", stack.ifEmpty { null })
        }
    }
}
