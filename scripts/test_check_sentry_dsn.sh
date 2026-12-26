#!/usr/bin/env bash
# test_check_sentry_dsn.sh — regression test for check_sentry_dsn.sh: warn mode never fails the
# build, fail mode only fails when the secret is absent, and a set secret always passes. Exit 0
# = the script behaved as every CI workflow using it depends on.
set -uo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."

failures=0
check() {
  local desc="$1" expected_rc="$2"
  shift 2
  "$@" >/dev/null 2>&1
  local rc=$?
  if [ "$rc" -ne "$expected_rc" ]; then
    echo "test_check_sentry_dsn: FAIL — $desc (expected exit $expected_rc, got $rc)" >&2
    failures=$((failures + 1))
  fi
}

unset SENTRY_DSN_FAKE
check "warn mode with no secret still exits 0" 0 \
  bash scripts/check_sentry_dsn.sh SENTRY_DSN_FAKE warn

check "fail mode with no secret exits 1" 1 \
  bash scripts/check_sentry_dsn.sh SENTRY_DSN_FAKE fail

export SENTRY_DSN_FAKE="https://key@sentry.example/1"
check "warn mode with secret set exits 0" 0 \
  bash scripts/check_sentry_dsn.sh SENTRY_DSN_FAKE warn
check "fail mode with secret set exits 0" 0 \
  bash scripts/check_sentry_dsn.sh SENTRY_DSN_FAKE fail
unset SENTRY_DSN_FAKE

if [ "$failures" -ne 0 ]; then
  echo "test_check_sentry_dsn: $failures failure(s)" >&2
  exit 1
fi
echo "test_check_sentry_dsn: OK"
