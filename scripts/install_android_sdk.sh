#!/usr/bin/env bash
# install_android_sdk.sh — deterministic Android SDK bootstrap for CI (android-ci.yml).
# android-actions/setup-android@v3's sdkmanager step was failing non-deterministically on the
# hosted runner, so CI installs the cmdline-tools build documented in INSTALLATION.md directly
# and runs sdkmanager itself: same package set android-dev.yml and the other release workflows
# already pin (platforms;android-35, build-tools;34.0.0).
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."

CMDLINE_TOOLS_BUILD="${ANDROID_CMDLINE_TOOLS_BUILD:-11076708}"
ANDROID_HOME="${ANDROID_HOME:?ANDROID_HOME must be set}"
mkdir -p "$ANDROID_HOME/cmdline-tools"

if [ ! -x "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" ]; then
  zip="$(mktemp -d)/cmdline-tools.zip"
  curl -fsSL -o "$zip" \
    "https://dl.google.com/android/repository/commandlinetools-linux-${CMDLINE_TOOLS_BUILD}_latest.zip"
  unzip -q "$zip" -d "$ANDROID_HOME/cmdline-tools"
  mv "$ANDROID_HOME/cmdline-tools/cmdline-tools" "$ANDROID_HOME/cmdline-tools/latest"
fi

sdkmanager="$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager"
yes | "$sdkmanager" --sdk_root="$ANDROID_HOME" --licenses >/dev/null
"$sdkmanager" --sdk_root="$ANDROID_HOME" "platform-tools" "platforms;android-35" "build-tools;34.0.0"
