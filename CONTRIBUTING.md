# Contributing

Issues and pull requests are welcome.

1. JDK 17 or later and the Android SDK (API 36); put `sdk.dir=...` into an untracked `local.properties`.
2. Make your change with a JVM unit test in `adnek/src/test/` (the core runs without an emulator or Robolectric).
3. Before you push: `./gradlew check` (unit tests and Android lint, no warnings).

Keep the SDK lean: no new runtime dependency without a strong reason, and nothing that identifies or fingerprints
users (no advertising id, no Android ID). The wire format follows the adnek collector (`POST /api/event`, protocol
v1); changes to it start in the main adnek repository.

By contributing you agree that your contribution is licensed under the MIT licence of this repository.
