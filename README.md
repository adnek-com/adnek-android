# adnek-android

Privacy-first app analytics for Android, for [adnek](https://adnek.com): screen views, events, goals, ecommerce, deep
link campaigns, installs and updates, and crash reports. Cookieless by default, no advertising id, no Android ID,
no fingerprinting. Kotlin, minSdk 23, no dependencies beyond the Android platform.

## Install

The SDK will be published to Maven Central as `com.adnek:adnek-android`; that is **not done yet**. Until then:

**JitPack** (builds a Git tag on first request):

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io")
    }
}

// app/build.gradle.kts
dependencies {
    implementation("com.github.adnek-com:adnek-android:v0.1.1")
}
```

**Composite build** (a local checkout next to your app):

```kotlin
// settings.gradle.kts of your app
includeBuild("../adnek-android") {
    dependencySubstitution { substitute(module("com.adnek:adnek-android")).using(project(":adnek")) }
}

// app/build.gradle.kts
dependencies {
    implementation("com.adnek:adnek-android:0.1.1")
}
```

In adnek, add an app (**Add app…**) with your package name as its domain, e.g. `com.example.shop`.

## Quick start

```kotlin
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Adnek.init(this, AdnekConfig(endpoint = "https://analytics.example.com", siteId = 7))
    }
}

// Anywhere, from any thread:
Adnek.trackScreen("Checkout")
Adnek.trackEvent("signup", props = mapOf("plan" to "pro"))
```

`endpoint` is the origin of your adnek instance (the SDK posts to `<endpoint>/api/event`) and must be HTTPS; `init`
throws `IllegalArgumentException` otherwise. Debuggable builds may use `http://localhost`, `http://127.0.0.1` and
`http://10.0.2.2` (emulator). Crash capture is on by default (`captureCrashes = false` turns it off).

Every call returns at once; the work happens on one background thread. Events are queued on the device and sent in
batches: every 30 seconds, as soon as 20 are waiting, when the network comes back and when the app goes to the
background. Each request carries the device time at sending (`sent`), so adnek corrects event times of devices whose
clock is wrong.

**Multi-process apps.** The SDK runs in the app's main process only. In other processes (components with
`android:process`) `init` and all other calls do nothing (with `debug = true` this is logged), because the processes
would share the SDK's files. Track from the main process.

## Screens

```kotlin
Adnek.trackScreen("Order History")                       // app://<package>/order-history
Adnek.trackScreen("Payment", path = "checkout/payment")  // app://<package>/checkout/payment
```

A screen view is a pageview of `app://<app id>/<path>` with the screen name as title, so all page reports, funnels
and segments work for screens. Without `path`, the name becomes the path (lower case, characters other than letters,
digits, `.`, `_` and `-` replaced by `-`). The app id is the package name; set `appId` in `AdnekConfig` if adnek
knows the app under another id.

**Activities.** `AdnekConfig(trackActivities = true)` tracks a screen whenever another activity comes to the front,
named after its class without the `Activity` suffix (`CheckoutActivity` → `Checkout`). Returning from the
background or rotating is no new screen view. Off by default.

**Jetpack Compose Navigation.** No extra dependency; add this next to your `NavHost`:

```kotlin
val navController = rememberNavController()
DisposableEffect(navController) {
    val listener = NavController.OnDestinationChangedListener { _, dest, _ -> dest.route?.let { Adnek.trackScreen(it.substringBefore('?')) } }
    navController.addOnDestinationChangedListener(listener)
    onDispose { navController.removeOnDestinationChangedListener(listener) }
}
```

A route `product/{id}` becomes the screen `app://<app id>/product/id`, so all products share one screen. With
type-safe routes (Navigation 2.8+) `route` is a class name; map it to a readable name (e.g. `dest.label`) first.

## Events, goals, search, links, content

```kotlin
Adnek.trackEvent("purchase_click", value = 49.9, props = mapOf("plan" to "pro", "yearly" to true))
Adnek.trackGoal(3, revenue = 10.0)                          // a goal of type "manual" (id from adnek)
Adnek.trackSearch("red mug", category = "Kitchen", count = 0) // 0 results: listed under "No results"
Adnek.trackOutlink("https://example.org/")
Adnek.trackDownload("https://example.org/catalog.pdf")
Adnek.trackContentImpression("Hero banner", piece = "winter-sale.png", target = "https://example.org/sale")
Adnek.trackContentInteraction("Hero banner", piece = "winter-sale.png")
```

Event names have 1–200 characters. Props: up to 30, keys `[A-Za-z0-9_.-]{1,64}`, values become strings of at most 256
characters; invalid props are dropped. Never put personal data (e-mail addresses, names) into names or props. A call
that breaks a rule (empty name, negative price, …) is dropped and logged as a warning, so it never fails a batch.

**Custom dimensions.** `Adnek.setDimension("plan", "pro")` adds the prop `plan=pro` to every event from then on
(screens, events, installs, crashes …), `Adnek.setDimension("plan", null)` removes it. Name the key in adnek under
Settings › Custom dimensions: scope *action* reports each event's value, scope *visit* the visit's first value. Same
key rules as props; held in memory only, so set it again at each app start; an event's own props win.

## Web views

To continue the app's visitor on your website in a `WebView` (one visitor, not two), load the page through
`webViewUrl`. It adds `adnek_xd=<install id>.<time>`, the hand-off of adnek's cross-domain linking:

```kotlin
webView.loadUrl(Adnek.webViewUrl("https://shop.example.com/help"))
```

Only with consent (`setConsent(true)`); otherwise the URL comes back unchanged. The id is valid for 2 minutes, so
call it right before loading. The page needs the tracker with `data-cross-domain` and the visitor's consent there.

## Ecommerce

Amounts are in the site currency.

```kotlin
val mug = AdnekItem(sku = "MUG-01", name = "Stoneware mug", category = "Kitchen", price = 14.9)

Adnek.trackProductView(mug)
Adnek.trackCartUpdate(listOf(AdnekItem("MUG-01", price = 14.9, quantity = 2)), total = 29.8) // the whole cart
Adnek.trackOrder(
    orderId = "A-10023", revenue = 34.7, subtotal = 29.8, tax = 4.76, shipping = 4.9, currency = "EUR",
    items = listOf(AdnekItem("MUG-01", name = "Stoneware mug", price = 14.9, quantity = 2)),
)
```

## Deep links and campaigns

Pass the link that opened the app; the next screen view carries its `utm_*`, `mtm_*` and `pk_*` parameters, so the
visit is attributed to the campaign. Other parameters are never sent.

```kotlin
override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    intent?.data?.let(Adnek::trackDeepLink) // before the first trackScreen
}
```

## Installs and updates

The first launch with the SDK sends `app_install`, the first launch of a new version `app_update` (with the previous
version). Both go out with the first event of the launch and take its screen, so an install via a deep link counts
for the link's campaign. Adding the SDK to an app that is already installed counts that first launch as an install.
The SDK's files are excluded from backups, so a restored app counts as a new install.

**Play install referrer (Android only).** To attribute installs from Google Play to their campaign, add Google's
Install Referrer library to your app; the SDK uses it when it is there and works as before without it:

```kotlin
// app/build.gradle.kts
dependencies {
    implementation("com.android.installreferrer:installreferrer:2.2")
}
```

On the first launch after an install the SDK reads the referrer once and sends its campaign parameters (`utm_*`,
`mtm_*`, `pk_*`; nothing else, e.g. no `gclid`) with `app_install` as `props.install_referrer`. adnek gives the
install, and the visit it starts, that campaign unless the first screen came from a deep link with a campaign of its
own. Play's value for installs without a campaign link (`utm_source=google-play&utm_medium=organic`) counts as no
campaign. Links: `https://play.google.com/store/apps/details?id=<package>&referrer=utm_source%3Dnewsletter%26utm_campaign%3Dspring`.
The referrer must arrive before the install event is sent (usually well under a second; sending waits 30 seconds or
20 events). Only Android has this: iOS has no install referrer, and the Flutter and React Native SDKs need a native
plugin for it, later.

## Errors and crashes

```kotlin
try {
    checkout()
} catch (e: IOException) {
    Adnek.trackException(e) // handled; trackException(e, fatal = true) also sends at once
}
```

At most 5 exceptions of one class per minute are kept; the rest are dropped (logged with `debug = true`), so an error
in a loop does not flood the queue.

**Crash capture** (on by default) wraps the default uncaught exception handler: the crash is written to the app's
private storage synchronously on the crashing thread, then the previous handler runs as before, so the app still
ends normally and other crash reporters (initialised before or after adnek) still see the crash. The crash is sent
at the next launch together with the screen it happened on.

What is sent: the exception class, its message (at most 256 characters) and the stack trace with its causes (at most
16 KiB). E-mail addresses and runs of 7 or more digits are replaced before anything is stored or sent (the server
scrubs again). Native (NDK) crashes and ANRs are not captured. R8/ProGuard stack traces are not deobfuscated yet.

## Consent and GDPR

By default the SDK is cookieless: it sends a random visitor id that is new for every app launch. It is never kept
beyond that: the only copies on the device are in the events of that launch still waiting in the queue (until they
are sent, at most 24 hours). adnek turns it into a daily hash on the server, so visitors cannot be followed across
days; visitors then count app launches per day. Nothing that links launches or identifies the user is stored on the
device, so this mode needs no consent banner in most setups (check with your privacy counsel).

```kotlin
Adnek.setConsent(true)            // user agreed: a random install id is stored and sent with `consent: true`
Adnek.setConsent(false)           // withdrawn: the id is deleted and the queue rewritten at once (see below)
Adnek.setOptOut(true)             // at once: nothing more is tracked or sent, the queue is deleted; persisted
Adnek.setUserId("customer-4711")  // only sent with consent; adnek stores a keyed hash, never the id
Adnek.hasConsent                  // the current choices, e.g. to show your consent dialog only once
Adnek.isOptedOut                  // (Java: Adnek.hasConsent(), Adnek.isOptedOut())
```

Both getters reflect a call at once. Right after `init` they wait until the stored state is read (a few
milliseconds, at most a second); before `init` they return `false`.

Call `setUserId` after sign-in (and at app start when signed in) and `setUserId(null)` after sign-out. Without consent
it is held in memory only; with consent it is part of the queued events until they are sent. When consent is
withdrawn, the queue file is rewritten right away: queued events lose the install id, the user id and the consent
flag and carry the per-launch id instead. The SDK never reads the advertising id, the Android ID, the IMEI, accounts,
contacts or location.

### What is stored on the device

In `noBackupFilesDir/adnek/` (app-private, excluded from backups and device transfers):

| File | Content | When |
|---|---|---|
| `queue` | Events not sent yet, one JSON object per line (at most 1000 and about 2 MB; older than 24 h dropped), each as sent: with the visitor id (the per-launch id, or the install id with consent) and, with consent, the user id | until sent; deleted on opt-out; rewritten without install id and user id when consent is withdrawn |
| `state` | App version of the last launch (install/update detection); `optout=true` after an opt-out; `vid` = random install id | version always; opt-out after a choice; `vid` only with consent |
| `crash` | An uncaught exception not sent yet (an event like those in `queue`) | from a crash to the next launch |

Files ending in `.tmp` or `.prev` are short-lived copies made while one of these files is replaced or read.

### What is sent with every event

App version and build, platform (`android`), OS version, device model (`Build.MODEL`), device type (mobile, tablet,
tv), screen size in dp, locale, network type (wifi, cellular, ethernet, other or offline, read when the event is
queued), SDK version, the client time (`ts`), a random event id (`eid`), the visitor id
described above, and the user agent `adnek-android/0.1.1 (Android 15; Pixel 8) com.example.shop/2.4.1`. The
server sees the IP address as with any request and anonymises it; it is never stored raw.

## Google Play data safety form

What the SDK collects for you (you are the developer collecting it; adnek is your own instance or processor, so
this is not "sharing" in Play's terms). Add what your own calls send:

| Play data type | Collected? | Notes |
|---|---|---|
| App activity › App interactions | Yes | Screen views, events, goals, content interactions |
| App activity › In-app search history | If you call `trackSearch` | |
| App info and performance › Crash logs | Yes, unless `captureCrashes = false` | |
| App info and performance › Diagnostics | If you call `trackException` | Handled errors |
| Financial info › Purchase history | If you call `trackOrder` / `trackCartUpdate` | |
| Personal info › User IDs | If you call `setUserId` | Only sent with consent |
| Device or other IDs | If you call `setConsent(true)` | A random app-scoped install id, not a device id |
| Location › Approximate location | If your adnek instance resolves countries/cities from the IP | The IP is anonymised |

Purpose: **Analytics** (and **App functionality** for crash logs if you use them to fix bugs). Encrypted in transit:
**yes** (HTTPS is enforced). Users can request deletion: through you (adnek deletes per site and retention period).
Collection is optional for the user if your app offers an opt-out (`setOptOut`).

## Troubleshooting

- **Nothing arrives.** Init with `debug = true` and watch Logcat with the tag `adnek`: every queued event and every
  response is logged. `dryRun = true` logs events without sending them.
- **Send now.** `Adnek.flush()` sends the queue immediately, ignoring a running backoff. After a `429` it still waits
  for the time the server asked for (`Retry-After`, at least 1 second).
- **Emulator with a local adnek.** Use `http://10.0.2.2:<port>` in a debuggable build and allow cleartext for that
  host in your debug network security config (Android blocks plain HTTP by default since API 28).
- **`400` in the log.** The site id is wrong or the site is not an app.
- **`202` but no data.** The event was filtered on purpose: the app id (`app://<app id>/…`) is not one of the app's
  hosts in adnek (set `appId` if your iOS and Android ids differ), or the app's exclusion lists matched.
- **Events from the background arrive late.** Android may freeze the process right after the app goes to the
  background; whatever was not sent stays queued and is sent at the next launch (within 24 hours).
- **An event counted twice.** Each event carries a random id (`eid`), so a retry after a timeout is stored once. In
  cookieless mode the visitor id changes at the app's midnight, so a retry that crosses it can count twice.
- **R8 / ProGuard.** No rules needed; the SDK uses no reflection.
- **Java.** All methods are static: `Adnek.trackEvent("signup");`.

## Licence

MIT, see [LICENSE](LICENSE).
