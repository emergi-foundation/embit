#!/usr/bin/env bash
# verify.sh — the Ralph loop's definition of done for embit. Exit 0 = accept.
#   bash verify.sh          hygiene + toolchain + unit tests (shared, androidApp dev flavor) + shared JaCoCo floor
#   bash verify.sh --full   … plus the dev debug APK
# Gradle runs without a daemon so a loop worktree never leaves a JVM behind; ~/.gradle caches are shared.
set -uo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")"
export JAVA_HOME="${JAVA_HOME:-/usr/lib/jvm/java-21-openjdk-amd64}"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/android-sdk}"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
fail() { echo "verify: FAIL — $*" >&2; exit 1; }

# 1. Hygiene: build output and local secrets are never tracked.
n=$(git ls-files | grep -c '/build/' || true)
[ "$n" -eq 0 ] || fail "$n tracked files under a build/ directory"
for f in androidApp/google-services.json keystore.properties local.properties; do
  git ls-files --error-unmatch "$f" >/dev/null 2>&1 && fail "$f must never be tracked"
done
# No literal credential in any tracked file (prints file:line and the rule, never the value).
python3 -m unittest -q scripts/test_secret_scan.py 2>/dev/null || fail "secret scan self-test"
python3 scripts/secret_scan.py || fail "secret scan: literal credential in a tracked file"

# 2. Toolchain (a loop worktree has no local.properties; ANDROID_HOME covers it).
bash scripts/check_env.sh || fail "toolchain check failed"

# 3. A worktree lacks the gitignored google-services.json; borrow the loop root's copy so the
#    build matches CI (the Firebase plugins are skipped when it is absent, see androidApp/build.gradle.kts).
if [ ! -f androidApp/google-services.json ]; then
  src="${ORCH_PROJECT_ROOT:-$HOME/Documents/loop-roots/embit}/androidApp/google-services.json"
  [ -f "$src" ] && cp "$src" androidApp/google-services.json
fi

# 4. Tests + coverage floor in one Gradle invocation; --full adds the APK.
tasks=(:shared:testDebugUnitTest :androidApp:testDevDebugUnitTest :shared:jacocoTestCoverageVerification)
[ "${1:-}" = "--full" ] && tasks+=(:androidApp:assembleDevDebug)
# --build-cache: measured 2026-12-29 (docs/perf/speed-targets-2026-12-29.md); the cache store in
# ~/.gradle survives `clean`, so a loop worktree reuses unchanged module outputs. The secret scan
# above is a plain process and validateSigning* is not cacheable: both run fresh every time.
./gradlew --no-daemon --console=plain --build-cache "${tasks[@]}" || fail "gradle ${tasks[*]}"
echo "verify: OK"
