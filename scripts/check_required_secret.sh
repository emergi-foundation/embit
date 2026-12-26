#!/usr/bin/env bash
# check_required_secret.sh — gate a CI step on whether a named secret/env value is set.
# Used by the dev/QA/staging/production/release workflows to decide whether a missing
# SENTRY_DSN_*/SENTRY_AUTH_TOKEN should just warn (dev, QA, a fork PR that gets no secrets) or
# fail the build (staging, production, release). Never prints the value itself.
#
#   bash scripts/check_required_secret.sh NAME VALUE MODE
#     MODE=warn  empty VALUE prints a warning and exits 0 (build continues)
#     MODE=fail  empty VALUE prints an error and exits 1 (build stops)
#     any MODE with a non-empty VALUE exits 0
set -uo pipefail

name="${1:?usage: check_required_secret.sh NAME VALUE MODE}"
value="${2-}"
mode="${3:?usage: check_required_secret.sh NAME VALUE MODE}"

if [ -n "$value" ]; then
  echo "check_required_secret: OK — $name is set"
  exit 0
fi

case "$mode" in
  warn)
    echo "::warning::check_required_secret: $name is not set for this build — it will not report to Sentry"
    exit 0
    ;;
  fail)
    echo "::error::check_required_secret: $name is required for this build and is not set"
    exit 1
    ;;
  *)
    echo "check_required_secret: unknown mode '$mode' (expected warn or fail)" >&2
    exit 1
    ;;
esac
