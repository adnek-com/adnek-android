# Contributing

Issues and pull requests are welcome.

1. JDK 17 or later and the Android SDK (API 36); put `sdk.dir=...` into an untracked `local.properties`.
2. Make your change with a JVM unit test in `adnek/src/test/` (the core runs without an emulator or Robolectric).
3. Before you push: `./gradlew check` (unit tests and Android lint, no warnings).

Keep the SDK lean: no new runtime dependency without a strong reason, and nothing that identifies or fingerprints
users (no advertising id, no Android ID). The wire format follows the adnek collector (`POST /api/event`, protocol
v1); changes to it start in the main adnek repository.

By contributing you agree that your contribution is licensed under the MIT licence of this repository.

## Releasing

Maven Central needs the owner's accounts; nothing below is set up yet.

Once: a [Central Portal](https://central.sonatype.com) account with the namespace `com.adnek` verified (a DNS TXT
record on adnek.com), and a GPG key whose public part is on `keys.openpgp.org` or `keyserver.ubuntu.com`.

Per release:

1. Set the version in `gradle.properties` (`VERSION_NAME`) and `AppContext.kt` (`SDK_VERSION`; a test keeps them
   equal), update `CHANGELOG.md`, commit.
2. Build the signed bundle (signing is on only when `signingKey` is set):

   ```sh
   export ORG_GRADLE_PROJECT_signingKey="$(gpg --armor --export-secret-keys <key id>)"
   export ORG_GRADLE_PROJECT_signingPassword=<passphrase>
   ./gradlew clean check publishReleasePublicationToStagingRepository
   cd adnek/build/staging && zip -r ../adnek-android-<version>.zip com
   ```

3. Upload the zip on the Central Portal (**Publish Component**), wait for validation, then **Publish**.
4. Tag the commit `v<version>` and push the tag. JitPack builds a tag on first request (`jitpack.yml`, JDK 17) and
   passes it as `-Pversion`, which overrides `VERSION_NAME` (so does the `VERSION` environment variable).
