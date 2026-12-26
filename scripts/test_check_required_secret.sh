#!/usr/bin/env bash
# test_check_required_secret.sh — exercises every outcome of check_required_secret.sh. No secret
# value is needed: warn+empty passes with a warning, fail+empty fails, any mode with a value passes.
set -uo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."
rc=0

check() {
  local desc="$1"; shift
  if "$@"; then :; else echo "test_check_required_secret: FAIL — $desc" >&2; rc=1; fi
}

out="$(bash scripts/check_required_secret.sh SOME_DSN "" warn 2>&1)"; st=$?
check "warn+empty exits 0" [ "$st" -eq 0 ]
check "warn+empty mentions the name, not a value" bash -c "echo \"$out\" | grep -q SOME_DSN"

bash scripts/check_required_secret.sh SOME_DSN "" fail >/dev/null 2>&1
check "fail+empty exits non-zero" [ "$?" -ne 0 ]

bash scripts/check_required_secret.sh SOME_DSN "https://key@example/1" warn >/dev/null 2>&1
check "warn+value exits 0" [ "$?" -eq 0 ]

bash scripts/check_required_secret.sh SOME_DSN "https://key@example/1" fail >/dev/null 2>&1
check "fail+value exits 0" [ "$?" -eq 0 ]

bash scripts/check_required_secret.sh SOME_DSN "" bogus >/dev/null 2>&1
check "unknown mode exits non-zero" [ "$?" -ne 0 ]

if [ "$rc" -eq 0 ]; then
  echo "test_check_required_secret: OK"
fi
exit $rc
