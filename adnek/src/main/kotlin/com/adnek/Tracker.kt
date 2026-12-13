package com.adnek

import org.json.JSONObject
import java.io.File
import java.security.SecureRandom
import java.util.Properties
import java.util.UUID

/**
 * The SDK's state and event building, free of Android APIs. Every method except [persistCrash] runs on the SDK's
 * single worker thread ([Adnek] posts to it), so state needs no locks; fields [persistCrash] reads from a crashing
 * thread are volatile.
 *
 * Files in [dir] (app-private, excluded from backups): `queue` (events not sent yet), `state` (app version of the
 * last launch, opt-out, install id with consent) and `crash` (a crash written by the crashing thread, queued at the
 * next launch).
 */
internal class Tracker(
    private val siteId: Int,
    private val ctx: AppContext,
    private val dir: File,
    transport: Transport,
    scheduleRetry: (Long) -> Unit,
    private val log: (String) -> Unit,
    private val dryRun: Boolean = false,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val stateFile = File(dir, "state")
    private val crashFile = File(dir, "crash")
    private val state = Properties()

    val queue = EventQueue(File(dir, "queue"))
    private val dispatcher = Dispatcher(queue, transport, ::prepare, scheduleRetry, log, clock)

    /** Random per launch, never stored: the visitor id without consent. */
    private val launchVid = randomHex()

    @Volatile private var installId: String? = null // set = consent given

    @Volatile var optedOut = false
        private set

    @Volatile private var userId: String? = null

    @Volatile private var screenUrl = "app://${ctx.appId}/"

    private var campaign: String? = null // query of the last deep link, for the next screen view

    /**
     * app_install / app_update of this launch. It waits for the first event and takes its URL (with a deep link's
     * campaign), so the install shares the visit, entry screen and campaign of the first screen instead of opening a
     * visit of its own at `app://<app id>/`. Without an event it goes out with the next flush.
     */
    @Volatile private var launch: Pair<String, JSONObject>? = null
    private var launchTs = 0L

    val hasConsent: Boolean get() = installId != null

    /** The visitor id sent now: the install id with consent, else the per-launch id. */
    val visitorId: String get() = installId ?: launchVid

    /** Loads the stored state, detects an install or update, and queues a crash of the previous launch. */
    fun start() {
        runCatching { stateFile.inputStream().use(state::load) }
        optedOut = state.getProperty(OPT_OUT) == "true"
        installId = state.getProperty(INSTALL_ID)

        val prev = state.getProperty(VERSION)
        launchTs = clock()
        launch = when (prev) {
            null -> "app_install" to JSONObject()
            ctx.version -> null
            else -> "app_update" to JSONObject().put("props", JSONObject().put("prev_version", clip(prev, MAX_PROP_VALUE)))
        }
        if (prev != ctx.version) {
            state.setProperty(VERSION, ctx.version)
            saveState()
        }

        if (crashFile.exists()) {
            runCatching { crashFile.readLines() }.getOrDefault(emptyList()).forEach { line ->
                runCatching { if (!optedOut) queue.add(line, JSONObject(line).getLong("ts")) }
            }
            crashFile.delete()
        }
        if (optedOut) queue.clear()
        if (queue.size > 0 && !dryRun) dispatcher.flush()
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

    // --- tracking ---

    /** Queues an event of [type] with [fields] (null values are left out), happened at [ts]. */
    fun track(type: String, fields: JSONObject, ts: Long) {
        if (optedOut) return
        val e = event(type, fields, ts)
        releaseLaunch(e.optString("url"))
        enqueue(e)
    }

    /** A screen view: remembers the screen for later events and adds a pending deep link campaign. */
    fun screen(title: String, slug: String, ts: Long) {
        if (optedOut) return
        val url = clip("app://${ctx.appId}/$slug", MAX_URL)
        screenUrl = url
        val q = campaign
        campaign = null
        val full = if (q == null || url.length + q.length + 1 > MAX_URL) url else "$url?$q"
        track("pageview", JSONObject().put("url", full).put("title", clip(title, MAX_TITLE)), ts)
    }

    fun deepLink(query: String) {
        campaign = query
    }

    /** Sends queued events; [force] ignores a running backoff. */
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
            if (dryRun) return log("dry run, crash: $e")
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
        e.put("ts", ts)
            .put("eid", UUID.randomUUID().toString()) // kept with the queued event: a retry sends the same id
            .put("vid", visitorId)
        if (consent) e.put("consent", true).put("uid", userId)
        e.put("app", ctx.app())
        if (ctx.screen.isNotEmpty()) e.put("screen", ctx.screen)
        if (ctx.lang.isNotEmpty()) e.put("lang", ctx.lang)
        return e
    }

    private fun enqueue(e: JSONObject) {
        val json = e.toString()
        if (dryRun) return log("dry run: $json")
        log("queued: $json")
        queue.add(json, e.getLong("ts"))
        if (queue.size >= FLUSH_AT) dispatcher.flush()
    }

    /** Consent revoked after an event was queued: send it without the install id and user id. */
    private fun prepare(json: String): String {
        if (installId != null || !json.contains("\"consent\":true")) return json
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

        private const val VERSION = "version"
        private const val OPT_OUT = "optout"
        private const val INSTALL_ID = "vid"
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
