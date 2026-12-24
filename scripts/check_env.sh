#!/usr/bin/env bash
# Headless toolchain check for embit (muir loop root, loop worktrees, CI). Exit 0 = OK.
#   JDK >= 17, Android SDK with platforms;android-35 + build-tools;34.0.0, licenses accepted.
#   google-services.json is gitignored: WARN only (Firebase Gradle plugins are skipped without it).
set -uo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."
rc=0
say() { printf '%-4s %s\n' "$1" "$2"; }
java_bin="${JAVA_HOME:+$JAVA_HOME/bin/}java"
jv=$("$java_bin" -version 2>&1 | head -1 | sed -E 's/.*"([0-9]+)[.".].*/\1/')
if [ "${jv:-0}" -ge 17 ] 2>/dev/null; then say OK "java $jv (${JAVA_HOME:-system java})"; else say FAIL "java >= 17 required (found '${jv:-none}'); set JAVA_HOME"; rc=1; fi
sdk=$(sed -n 's/^sdk\.dir=//p' local.properties 2>/dev/null | head -1); sdk="${sdk:-${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}}"
if [ -n "$sdk" ] && [ -d "$sdk/platforms/android-35" ] && [ -d "$sdk/build-tools/34.0.0" ]; then say OK "android sdk $sdk (platforms;android-35, build-tools;34.0.0)"; else say FAIL "android sdk with platforms;android-35 + build-tools;34.0.0 (local.properties sdk.dir or ANDROID_HOME); found '${sdk:-none}'"; rc=1; fi
if [ -n "$sdk" ] && [ -f "$sdk/licenses/android-sdk-license" ]; then say OK "sdk licenses accepted"; else say FAIL "sdk licenses not accepted (yes | sdkmanager --licenses)"; rc=1; fi
if [ -f androidApp/google-services.json ]; then say OK "androidApp/google-services.json present"; else say WARN "androidApp/google-services.json missing (gitignored) — Firebase plugins skipped; unit tests still run"; fi
exit $rc
