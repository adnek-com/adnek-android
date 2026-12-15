# Changelog

## Unreleased

- Play install referrer: with Google's Install Referrer library in the app (optional, `compileOnly` in the SDK),
  the first launch reads the referrer once and sends its campaign parameters with `app_install`
  (`props.install_referrer`); adnek attributes the install to that campaign. Apps without the library work as before
  (a consumer ProGuard rule keeps R8 quiet about the missing classes).

## 0.1.1 (2026-12-14)

- `Adnek.hasConsent` and `Adnek.isOptedOut` (Java: `hasConsent()`, `isOptedOut()`), like in the other adnek SDKs.
- The queue is sent when the network comes back (like iOS), ignoring a running backoff; the SDK now declares
  `ACCESS_NETWORK_STATE`.
- `setDimension(key, value)`: a custom dimension added as a prop to every later event (`null` removes it).
- `webViewUrl(url)`: the URL with the consented visitor id (`adnek_xd`), so a web page in a WebView continues the
  visitor.
- Every event carries the network type in `app.network_type` (`wifi`, `cellular`, `ethernet`, `other`, `offline`),
  read from `ConnectivityManager` when the event is queued (reported by adnek with its `network_type` dimension;
  older servers ignore it).

## 0.1.0

First release (wire protocol v1).

Hardened after review before the release:

- Crashes are captured from `init` on, also while the backlog of earlier launches is being sent.
- Withdrawing consent rewrites the queue file at once (no install id, user id or consent flag left on disk);
  opting out stops a send in progress after its current request.
- Runs in the app's main process only; calls in other processes do nothing.
- `429`: `flush()` no longer skips the server's `Retry-After`, which counts as at least 1 second.
- At most 5 exceptions per class and minute; `trackException` builds the report on the worker thread.
- A full queue drops its oldest 10 % at once; sent events leave the file once per send run, not per batch.
- URL limits count UTF-8 bytes like the collector; the debug log masks the user id.
- Publishing: POM developers and SCM, javadoc jar, optional signing, `-Pversion` / `VERSION` override.

Features:

- Screen views (`trackScreen`, optional automatic activity tracking, a Compose Navigation snippet), custom events,
  manual goals, in-app search, outlinks, downloads, content impressions and interactions.
- Ecommerce: product views, cart updates, orders.
- Deep link campaigns (`trackDeepLink`), automatic `app_install` and `app_update`.
- Exceptions (`trackException`) and automatic crash capture: written to disk at the crash, sent at the next launch;
  e-mail addresses and long digit runs are scrubbed.
- Cookieless by default; consent, opt-out and user id.
- Persistent offline queue (1000 events, 24 h), batches of up to 50 events / 60 KiB, one request at a time, retries
  with backoff, `Retry-After`, `flush`, `debug`, `dryRun`.
- Clock skew correction (`sent` per request) and idempotent retries (`eid` per event).
- `400` responses: only the events listed as invalid are dropped, the rest is resent at once.
