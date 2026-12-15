package com.adnek

import android.content.Context
import com.android.installreferrer.api.InstallReferrerClient
import com.android.installreferrer.api.InstallReferrerStateListener
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The Google Play install referrer, read once on the first launch after an install. The library
 * (`com.android.installreferrer:installreferrer`) is optional: the SDK compiles against it but does not bring it,
 * so an app without it gets no referrer and nothing else changes. Only this class touches the library, and only after
 * [available] found it, so apps without it never load a missing class.
 */
internal object PlayReferrer {
    /** Whether the app ships the Install Referrer library. */
    fun available(): Boolean = runCatching { Class.forName("com.android.installreferrer.api.InstallReferrerClient") }.isSuccess

    /** Reads the referrer and calls [done] once, with it or with null (not installed from Play, service missing, error). */
    fun read(context: Context, done: (String?) -> Unit) {
        val once = AtomicBoolean(false)
        val finish = { ref: String? -> if (once.compareAndSet(false, true)) done(ref) }
        if (!available()) return finish(null)
        runCatching {
            val client = InstallReferrerClient.newBuilder(context).build()
            client.startConnection(object : InstallReferrerStateListener {
                override fun onInstallReferrerSetupFinished(responseCode: Int) {
                    val ref = if (responseCode == InstallReferrerClient.InstallReferrerResponse.OK) {
                        runCatching { client.installReferrer.installReferrer }.getOrNull()
                    } else {
                        null
                    }
                    runCatching { client.endConnection() }
                    finish(ref)
                }

                override fun onInstallReferrerServiceDisconnected() = finish(null)
            })
        }.onFailure { finish(null) }
    }
}
