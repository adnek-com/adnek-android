package com.adnek

import android.app.Activity
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** [Adnek.begin] (the part of init after reading the Android context), crash capture, lifecycle and process check. */
class StartupTest {
    private val dir = tempDir()
    private val transport = FakeTransport()
    private val original = Thread.getDefaultUncaughtExceptionHandler()

    @After fun tearDown() {
        Thread.setDefaultUncaughtExceptionHandler(original)
        Adnek.install(null, null)
    }

    private fun tracker() = Tracker(7, AppContext("com.example.shop", version = "1.0"), { dir }, transport, {}, {})

    @Test fun crashesAreCapturedBeforeTheWorkerRanAndThePreviousHandlerStillRuns() {
        val now = System.currentTimeMillis()
        File(dir, "queue").writeText(event(1, now) + "\n") // backlog of an earlier launch
        val previous = mutableListOf<Throwable>()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> previous += e }
        val tasks = ArrayDeque<Runnable>()

        Adnek.begin(tracker(), { tasks += it }, captureCrashes = true)
        // The worker has not run anything yet (it could be busy): a crash now is still written to disk.
        Thread.getDefaultUncaughtExceptionHandler()!!.uncaughtException(Thread.currentThread(), IllegalStateException("boom"))
        assertTrue(File(dir, "crash").readText().contains("IllegalStateException"))
        assertEquals("boom", previous.single().message)

        assertEquals(2, tasks.size)
        tasks.removeFirst().run() // start: loads, sends nothing
        assertEquals(0, transport.bodies.size)
        tasks.removeFirst().run() // the backlog send, a task of its own
        assertEquals(listOf("1", "exception"), transport.events(0).map { it.optString("type", it.optString("n")) })
    }

    @Test fun trackExceptionNeverThrowsIntoTheApp() {
        val warnings = mutableListOf<String>()
        Adnek.warn = { warnings += it }
        Adnek.begin(tracker(), { it.run() }, captureCrashes = false)
        Adnek.trackException(object : RuntimeException() {
            override fun toString(): String = throw IllegalStateException("broken toString")
        })
        assertTrue(warnings.single().contains("broken toString"))
    }

    class CheckoutActivity : Activity()

    @Test fun lifecycleTracksEachActivityOnceAndFlushesInTheBackground() {
        val t = tracker().also { it.start() }
        Adnek.install(t) { it.run() }
        val callbacks = Adnek.Lifecycle(trackActivities = true)
        val a = CheckoutActivity()
        callbacks.onActivityStarted(a)
        callbacks.onActivityResumed(a)
        callbacks.onActivityResumed(a) // back from the background: no new screen
        val queued = t.queue.entries.map { JSONObject(it.json) }
        assertEquals(listOf("app_install", "pageview"), queued.map { it.getString("type") })
        assertEquals("Checkout", queued[1].getString("title"))
        assertEquals(0, transport.bodies.size)
        callbacks.onActivityStopped(a)
        assertEquals(2, transport.events(0).size)
        assertEquals(0, t.queue.size)
    }

    @Test fun reconnectSendsTheQueueDespiteABackoffAndTheInstallKeepsWaiting() {
        File(dir, "queue").writeText(event(1, System.currentTimeMillis()) + "\n")
        val offline = FakeTransport(null, null)
        val t = Tracker(7, AppContext("com.example.shop", version = "1.0"), { dir }, offline, {}, {}).also { it.start() }
        Adnek.install(t) { it.run() }
        t.sendBacklog() // offline: fails and backs off
        val watch = Adnek.NetworkWatch()
        watch.changed("wifi", available = true) // forced despite the backoff, fails again
        watch.changed("cell", available = true) // a second network while online: nothing
        assertEquals(2, offline.bodies.size)
        watch.changed("wifi", available = false)
        watch.changed("cell", available = false)
        watch.changed("wifi", available = true) // back online
        assertEquals(3, offline.bodies.size)
        assertEquals(listOf(1), offline.events(2).map { it.getInt("n") })
        assertEquals(0, t.queue.size)
    }

    @Test fun onlyTheMainProcessRuns() {
        assertTrue(Adnek.isMainProcess("com.example.shop", "com.example.shop"))
        assertTrue(Adnek.isMainProcess(null, "com.example.shop")) // unknown: assume main
        assertFalse(Adnek.isMainProcess("com.example.shop:sync", "com.example.shop"))
    }
}
