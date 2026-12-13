package com.adnek.sample

import android.app.Activity
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import com.adnek.Adnek
import com.adnek.AdnekItem

class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        intent?.data?.let(Adnek::trackDeepLink) // campaign of the link that opened the app

        val layout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun button(label: Int, action: () -> Unit) =
            layout.addView(Button(this).apply { setText(label); setOnClickListener { action() } })

        button(R.string.track_event) { Adnek.trackEvent("sample_click", props = mapOf("button" to "event")) }
        button(R.string.track_order) {
            val mug = AdnekItem(sku = "MUG-01", name = "Stoneware mug", price = 14.9, quantity = 2)
            Adnek.trackOrder(orderId = "A-${System.currentTimeMillis()}", revenue = 29.8, items = listOf(mug))
        }
        button(R.string.track_exception) {
            try {
                error("Something went wrong for jane@example.com")
            } catch (e: IllegalStateException) {
                Adnek.trackException(e)
            }
        }
        button(R.string.consent) { Adnek.setConsent(true) }
        button(R.string.crash) { throw IllegalStateException("Sample crash") }
        setContentView(layout)
    }
}
