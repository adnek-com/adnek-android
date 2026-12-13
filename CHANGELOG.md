# Changelog

## 0.1.0

First release (wire protocol v1).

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
