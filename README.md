# Embit — Battery Monitoring & Energy Tracking

Embit is a Kotlin Multiplatform (KMP) Android app for the environmentally conscious smartphone
user. It tracks battery health in real time, analyzes usage patterns, and gives personalized
charging recommendations, with the goal of extending battery longevity and reducing the energy
footprint of personal devices.

**Package**: `eco.emergi.embit` · **Min SDK**: 24 (Android 7.0) · **Target SDK**: 35

## Layout

```
embit/
├── shared/                          # Kotlin Multiplatform shared code
│   ├── src/commonMain/
│   │   ├── kotlin/eco/emergi/embit/
│   │   │   ├── domain/             # Models, repository interfaces, use cases
│   │   │   ├── data/               # Repository implementations, emrgi API client
│   │   │   └── presentation/       # ViewModels with StateFlow
│   │   └── sqldelight/             # SQLDelight database schema (BatteryReading.sq)
│   └── src/androidMain/            # Android expect/actual: DB driver, battery monitor,
│                                    #   TokenStore, DeviceIdentity, Koin PlatformModule
├── androidApp/                      # Android application (Compose UI, Hilt, WorkManager)
├── docs/archive/                    # Superseded planning/progress docs (see docs/archive/README.md)
└── app/                             # Legacy pre-KMP Android app (deprecated)
```

See [`CLAUDE.md`](CLAUDE.md) for the full Clean Architecture breakdown (domain/data/presentation
layers) and the Koin (shared) / Hilt (androidApp) dependency-injection boundary.

## Flavors and emrgi hosts

The Android app builds three `environment` product flavors, each pointed at a different emrgi
backend host (`androidApp/build.gradle.kts`):

| Flavor | `API_BASE_URL` | Purpose |
|--------|-----------------|---------|
| `dev` | `https://dev.emrgi.coop` (override with `embit.apiBaseUrl` in `local.properties`) | Local development |
| `staging` | `https://staging.emrgi.coop` | Pre-production / QA |
| `production` | `https://www.emrgi.coop` | Public release |

```bash
./gradlew :androidApp:assembleDevDebug        # dev flavor, debug build
./gradlew :androidApp:assembleStagingDebug    # staging flavor
./gradlew :androidApp:assembleProductionRelease
```

## `verify.sh`

`bash verify.sh` is the definition of done for every change:

```bash
bash verify.sh          # hygiene + toolchain checks, shared & androidApp (dev) unit tests,
                         #   :shared:jacocoTestCoverageVerification (>= 0.60)
bash verify.sh --full   # ...plus the dev debug APK (:androidApp:assembleDevDebug)
```

It checks that no `build/` output or secrets (`google-services.json`, `keystore.properties`,
`local.properties`) are tracked, validates the local JDK/Android SDK toolchain
(`scripts/check_env.sh`), then runs `:shared:testDebugUnitTest`,
`:androidApp:testDevDebugUnitTest`, and the shared-module JaCoCo coverage gate via Gradle without
a daemon.

`android-ci.yml`'s `test` job additionally runs `scripts/secret_scan.py` (a no-literal-credential
check over every tracked file — `scripts/test_secret_scan.py` is its own self-test) and
`scripts/test_check_required_secret.sh` (self-test for `scripts/check_required_secret.sh`, the
script each workflow uses to warn or fail on a missing Sentry secret; see "CI/CD secrets" below).

## Backend integration (emrgi)

Embit is being integrated into the [emrgi](https://emrgi.coop) stack. The shared module talks to
the emrgi backend over HTTPS/JSON using Ktor 3 + kotlinx-serialization
(`shared/src/commonMain/kotlin/eco/emergi/embit/data/emrgi/EmrgiApiClient.kt`), with
platform-specific `TokenStore` and `DeviceIdentity` implementations in `androidMain`. The contract
— `/auth/firebase/exchange`, `/api/v1/devices…`, `/api/v1/me/*`, `/api/v1/vpp/*` — is tracked by
the `EMBIT-B*` cards on the emrgi board and the integration plan
(`~/.claude/plans/replicated-discovering-stardust.md`); tests exercise it with Ktor's
`MockEngine`, never a live server (`EmrgiApiClientTest.kt`).

This is a migration in progress: the current Koin bindings in
`shared/src/androidMain/kotlin/eco/emergi/embit/di/PlatformModule.android.kt` still route sync,
preferences, feedback, analytics, and VPP data through Firestore. Each repository is swapped to
its emrgi-backed implementation behind that same binding as the corresponding `EMBIT-B*`/`EMBIT-A*`
card lands — see the "Ralph loop + emrgi integration" section of `CLAUDE.md`.

## Firebase scope

Firebase is scoped down to **Auth and Cloud Messaging only**. Firestore (sync, preferences,
feedback, VPP data) is still being replaced by the emrgi backend as the corresponding `EMBIT-B*`/
`EMBIT-A*` cards land (see above); Analytics, Remote Config, and Crashlytics have already been
replaced by `EmrgiAnalytics` (`POST /api/v1/events`), `EmrgiFeatureFlags` (`GET /api/v1/me/flags`),
and Sentry (`SentryCrashReporter`) respectively — card EMBIT-A7. `androidApp/google-services.json`
is gitignored and never committed; the `google-services` Gradle plugin is skipped at build time
when it is absent, so the shared module and its unit tests never require it. There is no
Crashlytics Gradle plugin any more.

## Release

The Android app is versioned in `androidApp/build.gradle.kts` (`versionCode` / `versionName`) and
changes are tracked in [`CHANGELOG.md`](CHANGELOG.md) following [Keep a
Changelog](https://keepachangelog.com/en/1.0.0/) and [Semantic
Versioning](https://semver.org/spec/v2.0.0.html). `bash verify.sh --full` builds the `dev` debug
APK for local/manual testing; release builds use the `production` flavor with the signing
configuration in `androidApp/build.gradle.kts` (keystore supplied via `keystore.properties` or
`KEYSTORE_*` environment variables — never committed). See `docs/archive/RELEASE_WORKFLOW.md` for
the historical (pre-emrgi) release process this is evolving from.

### CI/CD secrets

Secrets live in the repo's **Settings → Secrets and variables → Actions**, never in a tracked
file. `.github/workflows/android-ci.yml` (push/PR to `main`) needs none of them to pass: without
`GOOGLE_SERVICES_JSON` it just skips writing `androidApp/google-services.json`, and the
`google-services` Gradle plugin is skipped at build time when that file is absent (see "Firebase
scope" above), so `:androidApp:assembleDevDebug` still succeeds. Setting it there additionally
exercises the Firebase-enabled build path.

| Secret | Used by | Purpose |
|--------|---------|---------|
| `GOOGLE_SERVICES_JSON` | `android-ci.yml`, `android-qa.yml`, `android-staging.yml`, `android-release.yml` | Contents of `androidApp/google-services.json` (optional — see above) |
| `GOOGLE_SERVICES_JSON_PROD` | `android-production.yml` | Production-flavor `google-services.json` |
| `DEBUG_KEYSTORE_BASE64` | `android-qa.yml` | Base64-encoded debug keystore used to sign the QA build |
| `KEYSTORE_BASE64` | `android-production.yml` | Base64-encoded release keystore (`.jks`) |
| `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD` | `android-production.yml` | Release signing credentials |
| `FIREBASE_APP_ID`, `FIREBASE_SERVICE_CREDENTIALS` | `android-qa.yml`, `android-release.yml` | Firebase App Distribution upload |
| `SENTRY_DSN_DEV` | `android-ci.yml` | Dev-flavor Sentry DSN; missing only **warns** (`scripts/check_required_secret.sh ... warn`) |
| `SENTRY_DSN_STAGING` | `android-qa.yml` (warns), `android-staging.yml` (**fails**) | Staging-flavor Sentry DSN |
| `SENTRY_DSN_PRODUCTION` | `android-production.yml`, `android-release.yml` | Production-flavor Sentry DSN; missing **fails** the build |
| `SENTRY_AUTH_TOKEN` | `android-production.yml`, `android-release.yml` | Authenticates the Sentry Gradle plugin's ProGuard/R8 mapping upload; missing **fails** the build (a minified release must never ship with mapping upload silently disabled). Never written to `BuildConfig` — read from the environment only, so it never lands in the app or (GitHub Actions masks `env:`-injected secrets) the logs |

`SENTRY_ORG` and `SENTRY_PROJECT` are plain (non-secret) **repository variables**, not secrets —
set them under **Settings → Secrets and variables → Actions → Variables** if the Sentry Gradle
plugin's default resolution doesn't already find the right org/project. A build with a blank
`SENTRY_DSN_*` is not an error by itself: `SentryCrashReporter` just never initializes Sentry (see
`CLAUDE.md`'s "Ralph loop + emrgi integration" section); it is these CI workflows, not the Gradle
build, that decide whether a blank DSN is acceptable for that pipeline. See
[`docs/SENTRY_RUNBOOK.md`](docs/SENTRY_RUNBOOK.md) for how to send and find a test crash once the
secrets are set.

## Contributing

Fork or branch, open a pull request against `auto-save/master`, and make sure `bash verify.sh`
passes. See [`INSTALLATION.md`](INSTALLATION.md) for setup and [`TESTING.md`](TESTING.md) for the
testing strategy.

## Acknowledgements

Embit's original Android app and website were built by Jacob A. Smith, Prabhath Kotha, and Raj
Gandecha as a UNC Chapel Hill Comp 523 Software Engineering project, mentored by Jaime Vega and
advised by Dr. Jeff Terrell, with project vision from Eric Scheier. See `docs/archive/` for the
history of the v2.0 Kotlin Multiplatform rewrite.
