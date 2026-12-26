#!/usr/bin/env bash
# check_sentry_dsn.sh — gate a CI build on whether its Sentry DSN secret is set (card: crash
# reports really arrive from embit builds). dev/QA builds run with no secrets on a fork PR, so
# they only warn; staging/production/release builds ship to real members and must refuse to
# build silently blind, so they fail.
#
#   check_sentry_dsn.sh <ENV_VAR_NAME> <warn|fail>
#
# Reads the named variable from the environment (never pass the secret value as an argument —
# GitHub Actions only masks values it already knows came from `secrets.*`, and argv shows up in
# `ps`/step logs).
set -uo pipefail

var_name="${1:?usage: check_sentry_dsn.sh <ENV_VAR_NAME> <warn|fail>}"
severity="${2:?usage: check_sentry_dsn.sh <ENV_VAR_NAME> <warn|fail>}"
value="${!var_name:-}"

if [ -n "$value" ]; then
  echo "check_sentry_dsn: $var_name is set — crash reporting enabled for this build."
  exit 0
fi

if [ "$severity" = "fail" ]; then
  echo "::error::$var_name is not set — refusing to build without crash reporting configured."
  exit 1
fi

echo "::warning::$var_name is not set — this build will ship with crash reporting disabled."
exit 0
