# embit speed targets, measured 2026-12-29

Measured for the card "Give embit speed targets for its build, app start and sync"
(fleet-asana-embit-speed-targets). `config/speed.yaml` carries each target at 1.5x
the baseline chosen below; the weekly speed check on Fleet Orchestrator reads it.

## How

- Tree: this branch at the commit before this file was added, in a fresh worktree.
- Before every timed run: `./gradlew --no-daemon --console=plain -q clean`.
- Timed command: `/usr/bin/time -v bash verify.sh --full` (the Ralph loop's definition of done:
  hygiene, secret scan, toolchain check, `:shared:testDebugUnitTest`,
  `:androidApp:testDevDebugUnitTest`, `:shared:jacocoTestCoverageVerification`,
  `:androidApp:assembleDevDebug`).
- Configurations, injected without editing verify.sh:
  - as-is: no Gradle build cache, no parallel builds (the loop's normal mode);
  - build cache: `GRADLE_OPTS=-Dorg.gradle.caching=true` (same as `--build-cache`);
  - parallel: `GRADLE_OPTS=-Dorg.gradle.parallel=true` (same as `--parallel`).
- Machine: the loop's build host, 16 CPU threads, 32 GiB RAM, Linux, OpenJDK 21, Gradle 8.7,
  shared `~/.gradle` caches. Other work was running on the host at the same time (a Python
  test loop and a four-process R job), so these are "what the loop sees" numbers, not a quiet
  benchmark. One as-is run was lost to the kernel reclaiming memory at 28.4 of 31.7 GiB used
  and was re-run; only completed runs are counted.
- Peak memory is the system-wide "used" figure sampled every 5 s during the run (MiB).
- Sync time is the JUnit `time` of `EmrgiSyncRepositorySyncTimingTest` (1,000 made-up readings
  against a Ktor `MockEngine` fake server, two 500-item batches).
  Only runs in which `:shared:testDebugUnitTest` actually executed count (a cached build restores the
  test report, time included, from an earlier build).

## Results

### As-is (baseline)

| run | wall clock | seconds | dev-debug APK bytes | sync 1,000 readings s | peak system MiB |
|---|---|---|---|---|---|
| 1 | 4:34.22 | 274 | 31,071,711 | 0.815 | 23874 |
| 3 | 7:37.95 | 458 | 31,071,711 | 1.134 | 22630 |
| 4 | 3:42.01 | 222 | 31,071,711 | 1.164 | 26194 |

Median full check: **274 s**.

### With the build cache (`--build-cache`)

| run | wall clock | seconds | dev-debug APK bytes | sync 1,000 readings s | peak system MiB |
|---|---|---|---|---|---|
| 1 | 0:36.83 | 37 | 31,071,711 | 1.303 | 16730 |
| 2 | 0:47.20 | 47 | 31,071,711 | 1.303 | 16770 |
| 3 | 0:56.91 | 57 | 31,071,711 | 1.303 | 16436 |

Median full check: **47 s**. Adopted. Median 47 s vs 274 s as-is (83 % faster), same dev-debug APK size, peak system memory no higher, same test and coverage result.

Secret scan on a cached build: `secret-scan: 331 tracked file(s) scanned, 0 finding(s)` (the scan is a plain Python step in verify.sh,
never a Gradle task, so the cache cannot skip it). Signing: `validateSigningDevDebug` was executed, not restored from the cache.

### With parallel builds (`--parallel`)

| run | wall clock | seconds | dev-debug APK bytes | sync 1,000 readings s | peak system MiB |
|---|---|---|---|---|---|
| 1 | 3:19.93 | 200 | 31,071,711 | 1.302 | 23206 |
| 2 | 3:46.93 | 227 | 31,071,711 | 1.511 | 25547 |
| 3 | 4:14.39 | 254 | 31,071,711 | 1.745 | 25810 |

Median full check: **227 s**. Not adopted: the build cache already took the win; one change at a time.

## Release app size: not measured

The card asked for the size of the release app file. `./gradlew :androidApp:assembleProductionRelease`
was tried with the local Android debug key passed through `KEYSTORE_FILE`/`KEYSTORE_PASSWORD`/
`KEY_ALIAS`/`KEY_PASSWORD` (a throwaway signature changes only the signature block) and failed at
configuration time, before any compile:

    Could not determine the dependencies of task ':androidApp:assembleProductionRelease'.
    > Could not create task ':androidApp:uploadSentryProguardMappingsProductionRelease'.
       > 'org.gradle.api.tasks.Exec io.sentry.android.gradle.tasks.SentryCliExecTask.setIgnoreExitValue(boolean)'

The pinned Sentry Android Gradle plugin (6.30.0) expects a newer Gradle Exec API than the wrapper's
Gradle 8.7. This is a repo bug independent of this card, filed as
`fleet-asana-embit-release-build-sentry-plugin`; `config/speed.yaml` carries `release_apk_bytes`
as `not_measured` with that reference, and the dev-debug APK stands in as the size target until it
is fixed.

## How the sync baseline was taken

Only runs in which `:shared:testDebugUnitTest` actually executed count: the three cached runs
restored the test report (time included) from an earlier build, so their identical 1.303 s is
not a measurement. The six executed timings, sorted: 0.815, 1.134, 1.164, 1.302, 1.511,
1.745 s (as-is runs 1, 3, 4 and parallel runs 1, 2, 3). Median (1.164 + 1.302) / 2 = **1.233 s**.

## Warm versus cold cache

`full_check_seconds` (71 s) assumes the warm `~/.gradle` build cache the loop's host keeps
between tasks. A cold cache (fresh host, evicted store, Gradle upgrade) is the as-is case:
median 274 s, so `full_check_cold_cache_seconds` is 411 s. The weekly check should compare a
cold run against that target rather than report a false regression.

## Targets written to config/speed.yaml

| target | baseline (cache) | target (1.5x) |
|---|---|---|
| full_check_seconds (warm cache) | 47 | 71 |
| full_check_cold_cache_seconds | 274 | 411 |
| release_apk_bytes | not measured | release build fails at configuration (see above) |
| dev_debug_apk_bytes (stand-in) | 31,071,711 | 46,607,566 |
| sync_1000_readings_seconds | 1.233 | 1.85 |
| app_start_seconds | not measured | no emulator in any existing check |

## Before / after

verify.sh before: as-is median 274 s. verify.sh after: cache median 47 s
(83 % faster).
