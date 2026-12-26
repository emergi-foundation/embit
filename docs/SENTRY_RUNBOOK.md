# Sentry runbook: sending and finding a test crash

Operator-only steps once the Sentry project and secrets exist (card EMBIT-R3 — the Sentry
project, `SENTRY_DSN_DEV`/`SENTRY_DSN_STAGING`/`SENTRY_DSN_PRODUCTION`, `SENTRY_AUTH_TOKEN`, and
optionally the `SENTRY_ORG`/`SENTRY_PROJECT` repository variables). Use a **staging** build so a
test crash is obviously not a production incident, and is easy to filter for in Sentry (see
"Where to look" below).

## 1. Get a staging build onto a device

Either install a build produced by `android-qa.yml` / `android-staging.yml` (download the
`embit-staging-debug-apk` artifact), or build locally:

```bash
./gradlew :androidApp:installStagingDebug
```

## 2. Grant crash-reporting consent

`SentryCrashReporter` never calls the Sentry SDK until the member has agreed — a crash from a
build where consent was never granted is dropped silently, by design (see
`shared/src/androidMain/kotlin/eco/emergi/embit/data/sentry/SentryCrashReporter.kt`). On the
device: **Settings → Privacy Settings** (or the analytics-consent screen shown during onboarding)
and enable **Crash Reports**.

## 3. Trigger a test crash

```bash
adb shell am crash eco.emergi.embit
```

Run this while the app is in the foreground. `am crash` raises a `RuntimeException` on the app's
main thread through the normal uncaught-exception path, which is exactly what Sentry's handler
captures — it is not a kill signal, so it exercises the same code path a real crash would.

## 4. Where to look in Sentry

Open the Sentry project (`https://sentry.io/organizations/<SENTRY_ORG>/projects/<SENTRY_PROJECT>/`,
using the values set for the `SENTRY_ORG`/`SENTRY_PROJECT` repository variables) → **Issues**, and
filter by **Environment = staging**. The build sets Sentry's own Environment field (not just a
tag) from the flavor via `BuildConfig.FLAVOR` (see `SentryConfigModule.kt` and
`DefaultSentryBridge.init`), so a staging crash never gets mixed in with production issues. The
event's stack trace should show readable class/method names (not obfuscated `a.b.c`) once a
release build's ProGuard/R8 mapping has been uploaded — confirm the mapping was *attempted* by
checking the `Build Production Release AAB`/`Build Production Release APK` step's log in
`android-production.yml`/`android-release.yml` for the Sentry Gradle plugin's upload task output
(a staging **debug** build is not minified, so it needs no mapping upload to already be readable).
