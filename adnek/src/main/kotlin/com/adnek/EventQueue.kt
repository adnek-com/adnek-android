package com.adnek

import org.json.JSONObject
import java.io.File

/**
 * Persistent, bounded event queue in [file]: one encoded event per line, oldest first. Adding appends a line; sending
 * and trimming rewrite the file (write a temporary file, then rename). Over [maxEvents] or [maxBytes] the oldest
 * events are dropped; events older than 24 hours are dropped before sending (the collector rejects them anyway).
 *
 * Not thread-safe: the SDK uses it from its single worker thread.
 */
internal class EventQueue(
    private val file: File,
    private val maxEvents: Int = 1000,
    private val maxBytes: Int = 2 * 1024 * 1024,
) {
    /** A queued event: its JSON and its client time (`ts`). Identity matters: [remove] matches instances. */
    class Entry(val json: String, val ts: Long)

    private val items = ArrayDeque<Entry>()
    private var bytes = 0

    init {
        if (file.exists()) {
            runCatching { file.readLines() }.getOrDefault(emptyList()).forEach { line ->
                // A line cut off by a crash or an unreadable one is dropped.
                val ts = runCatching { JSONObject(line).getLong("ts") }.getOrNull() ?: return@forEach
                items.addLast(Entry(line, ts))
                bytes += line.length
            }
            if (trim()) save()
        }
    }

    val size: Int get() = items.size

    /** Snapshot of the queued events, oldest first. */
    val entries: List<Entry> get() = items.toList()

    fun add(json: String, ts: Long) {
        items.addLast(Entry(json, ts))
        bytes += json.length
        if (trim()) save() else runCatching { file.parentFile?.mkdirs(); file.appendText(json + "\n") }
    }

    /**
     * The oldest events that fit one request: at most 50 events and [MAX_BATCH_BYTES] bytes. Drops stale events first.
     * [now] must be the device clock that wrote `ts`, so a wrong device clock does not expire events (the collector
     * corrects the clock with `sent`).
     */
    fun batch(now: Long): List<Entry> {
        val cutoff = now - MAX_AGE_MS
        if (items.removeAll { it.ts < cutoff }) {
            bytes = items.sumOf { it.json.length }
            save()
        }
        val out = ArrayList<Entry>()
        var size = 2
        for (e in items) {
            val n = e.json.toByteArray(Charsets.UTF_8).size + 1
            if (out.size == MAX_BATCH_EVENTS || (out.isNotEmpty() && size + n > MAX_BATCH_BYTES)) break
            out.add(e)
            size += n
        }
        return out
    }

    /** Removes sent or dropped events (by identity, so a queue cleared or trimmed meanwhile stays consistent). */
    fun remove(entries: Collection<Entry>) {
        val gone = entries.toSet()
        if (items.removeAll { it in gone }) {
            bytes = items.sumOf { it.json.length }
            save()
        }
    }

    fun clear() {
        items.clear()
        bytes = 0
        file.delete()
    }

    /** Drops the oldest events over the bounds; true when it dropped any. */
    private fun trim(): Boolean {
        var dropped = false
        while (items.size > maxEvents || (bytes > maxBytes && items.size > 1)) {
            bytes -= items.removeFirst().json.length
            dropped = true
        }
        return dropped
    }

    private fun save() {
        runCatching { writeAtomically(file, items.joinToString("") { it.json + "\n" }) }
    }

    companion object {
        const val MAX_AGE_MS = 24 * 60 * 60 * 1000L
    }
}

/** Writes [text] to a temporary file and renames it over [file], so a crash never leaves a half-written file. */
internal fun writeAtomically(file: File, text: String) {
    file.parentFile?.mkdirs()
    val tmp = File(file.path + ".tmp")
    tmp.writeText(text)
    // On Android (POSIX) rename replaces atomically; the fallback is for JVM tests on Windows.
    if (!tmp.renameTo(file)) {
        file.delete()
        tmp.renameTo(file)
    }
}
