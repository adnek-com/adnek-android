package com.adnek.sample

import android.app.Application
import com.adnek.Adnek
import com.adnek.AdnekConfig

class SampleApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // dryRun: events are logged to Logcat (tag "adnek") instead of sent. Point endpoint and siteId at your instance
        // and drop dryRun to send them.
        Adnek.init(
            this,
            AdnekConfig(
                endpoint = "https://analytics.example.com",
                siteId = 1,
                trackActivities = true,
                debug = true,
                dryRun = true,
            ),
        )
    }
}
