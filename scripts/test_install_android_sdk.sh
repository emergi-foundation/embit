#!/usr/bin/env bash
# test_install_android_sdk.sh — regression test for the `yes | sdkmanager --licenses` SIGPIPE
# that `set -euo pipefail` turns into a script abort (see install_android_sdk.sh). A fake
# sdkmanager closes stdin early, just like the real one does once every license is answered, and
# records whether it was reached for the package-install step. Exit 0 = the script survived.
set -uo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."

workdir="$(mktemp -d)"
trap 'rm -rf "$workdir"' EXIT

fake_home="$workdir/android-sdk"
mkdir -p "$fake_home/cmdline-tools/latest/bin"
marker="$workdir/install-called"

cat >"$fake_home/cmdline-tools/latest/bin/sdkmanager" <<SDKMANAGER
#!/usr/bin/env bash
if [[ "\$*" == *"--licenses"* ]]; then
  head -c 1 >/dev/null
  exit 0
fi
echo "\$*" >"$marker"
exit 0
SDKMANAGER
chmod +x "$fake_home/cmdline-tools/latest/bin/sdkmanager"

if ! ANDROID_HOME="$fake_home" bash scripts/install_android_sdk.sh; then
  echo "test_install_android_sdk: FAIL — script did not exit 0 (SIGPIPE from 'yes' aborted it?)" >&2
  exit 1
fi

if [ ! -f "$marker" ]; then
  echo "test_install_android_sdk: FAIL — package-install step was never reached" >&2
  exit 1
fi

if ! grep -q "platforms;android-35" "$marker"; then
  echo "test_install_android_sdk: FAIL — expected packages were not requested" >&2
  exit 1
fi

echo "test_install_android_sdk: OK"
