package com.adnek

import org.json.JSONObject
import kotlin.math.min
import kotlin.random.Random

/** A collector response: the status, the body and the `Retry-After` header. */
internal class Response(val status: Int, val body: String = "", val retryAfter: String? = null)

/** Posts a JSON body to the collector. Returns null on a network error; never throws. */
internal fun interface Transport {
    fun post(body: String): Response?
}

/**
 * Sends the queue in batches, one request at a time, and handles the collector's answers (wire protocol v1): 2xx
 * done; 400 drop the events the problem body lists as invalid and resend the rest (without that list: each event once
 * alone, then drop the failing ones); 413 split; 429 wait for Retry-After (at least 1 s, also for a forced flush);
 * 5xx and network errors keep the queue and back off exponentially (2 s to 5 min, with jitter).
 *
 * Not thread-safe: runs on the SDK's single worker thread, which also guarantees one request in flight.
 */
internal class Dispatcher(
    private val queue: EventQueue,
    private val transport: Transport,
    /** Checked before every request (opt-out, set from another thread): true ends the run. */
    private val stopped: () -> Boolean,
    /** Asks for a forced [flush] after the given delay in ms (backoff or Retry-After). */
    private val scheduleRetry: (Long) -> Unit,
    private val log: (String) -> Unit,
    private val clock: () -> Long,
    private val random: Random = Random.Default,
) {
    private var failures = 0
    private var rateLimited = false // blockedUntil comes from a 429

    /** While set and in the future, flushes wait (backoff; a 429's Retry-After even for forced ones). */
    var blockedUntil: Long? = null
        private set

    /** Sends until the queue is empty or a request fails. [force] ignores a running backoff, not a 429's Retry-After. */
    fun flush(force: Boolean = false) {
        val b = blockedUntil
        if (b != null && clock() < b && (!force || rateLimited)) return
        try {
            while (true) {
                val batch = queue.batch(clock())
                if (batch.isEmpty() || !send(batch)) return
            }
        } finally {
            queue.persist() // once per run, not per batch
        }
    }

    /** Sends [batch]; false stops the run (the queue is kept and a retry is scheduled). */
    private fun send(batch: List<EventQueue.Entry>): Boolean {
        if (stopped()) return false
        val res = post(batch)
        val status = res?.status ?: 0
        return when {
            status in 200..299 -> {
                queue.remove(batch)
                failures = 0
                blockedUntil = null
                rateLimited = false
                true
            }
            status == 400 && batch.size > 1 -> {
                val invalid = invalid(res?.body, batch.size)
                if (invalid == null) {
                    log("400 without a list of invalid events, sending them one by one: ${res?.body}")
                    return batch.all { send(listOf(it)) }
                }
                // The whole request was rejected: drop the listed events, resend the others at once.
                invalid.forEach { (i, detail) -> log("dropped an event the collector rejects: $detail\n${forLog(batch[i].json)}") }
                queue.remove(invalid.keys.map { batch[it] })
                val rest = batch.filterIndexed { i, _ -> i !in invalid }
                rest.isEmpty() || send(rest)
            }
            status == 400 || (status == 413 && batch.size == 1) -> {
                log("dropped an event the collector rejects ($status): ${res?.body}\n${forLog(batch[0].json)}")
                queue.remove(batch)
                true
            }
            status == 413 -> {
                val half = batch.size / 2
                send(batch.subList(0, half)) && send(batch.subList(half, batch.size))
            }
            status == 429 -> {
                val secs = res?.retryAfter?.trim()?.toLongOrNull()
                // At least 1 s: "Retry-After: 0" would otherwise retry at once, in a loop. At most a day.
                block(if (secs != null && secs >= 0) secs.coerceIn(1, 86_400) * 1000 else backoff(), rateLimited = true)
                false
            }
            else -> {
                block(backoff())
                false
            }
        }
    }

    private fun post(batch: List<EventQueue.Entry>): Response? {
        // `sent`: the device clock at this attempt (fresh per attempt, never queued). The collector shifts each `ts`
        // by server time − sent, so a wrong device clock does not misdate or drop events. Queued events are JSON
        // objects written by the SDK ("{...}"), so the field is put in front without re-encoding.
        val sent = clock()
        val body = batch.joinToString(",", "[", "]") { "{\"sent\":$sent," + it.json.substring(1) }
        val res = transport.post(body)
        log(if (res == null) "POST failed (network)" else "POST ${batch.size} event(s): ${res.status}")
        return res
    }

    /** Equal jitter: half the exponential delay fixed, half random. */
    private fun backoff(): Long {
        failures++
        val base = min(MIN_BACKOFF_MS shl min(failures - 1, 20), MAX_BACKOFF_MS)
        return base / 2 + (random.nextDouble() * base / 2).toLong()
    }

    private fun block(delayMs: Long, rateLimited: Boolean = false) {
        this.rateLimited = rateLimited
        blockedUntil = clock() + delayMs
        log("retrying in $delayMs ms")
        scheduleRetry(delayMs)
    }

    companion object {
        const val MIN_BACKOFF_MS = 2_000L
        const val MAX_BACKOFF_MS = 5 * 60_000L

        /**
         * The `invalid` member of a 400 problem body (`[{index, detail}]`) as index → detail, or null when it is
         * missing, unreadable or names no event of this batch (then the caller retries one by one, so it cannot loop).
         */
        fun invalid(body: String?, size: Int): Map<Int, String>? = runCatching {
            val list = JSONObject(body.orEmpty()).getJSONArray("invalid")
            val out = HashMap<Int, String>()
            for (k in 0 until list.length()) {
                val entry = list.optJSONObject(k) ?: continue
                val i = entry.opt("index") as? Int ?: continue
                if (i in 0 until size) out[i] = entry.optString("detail")
            }
            out.ifEmpty { null }
        }.getOrNull()
    }
}
