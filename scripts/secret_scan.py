#!/usr/bin/env python3
"""Fail if a tracked file carries a literal credential.

A small stand-in for gitleaks that needs nothing installed, so verify.sh and CI can run it
anywhere. It scans the files git tracks (the working-tree copies) and prints file:line and the
rule that matched, never the matched value.

    python3 scripts/secret_scan.py            # scan tracked files
    python3 scripts/secret_scan.py FILE ...   # scan just these files (used by the tests)

A line that really must hold a look-alike can carry the marker `secret-scan: allow`.
"""
from __future__ import annotations

import re
import subprocess
import sys
from pathlib import Path

ALLOW_MARK = "secret-scan: allow"

# Files that are themselves key material must never be tracked.
KEY_FILE_SUFFIXES = (".jks", ".keystore", ".p12", ".pfx", ".pem", ".key")
KEY_FILE_ALLOW = {"debug.keystore"}  # the Android SDK's public debug keystore name

# Values that are placeholders or references, not secrets.
PLACEHOLDER = re.compile(
    r"""^(?:
        \$\{?[A-Za-z_][A-Za-z0-9_.]*\}?      # $VAR, ${VAR}
      | \$\{\{.*\}\}                        # ${{ secrets.X }}
      | <[^>]*>                              # <placeholder>
      | \*+ | x{3,} | X{3,} | \.\.\.         # masks
      | (?:your|my|example|changeme|change_me|placeholder|redacted|dummy|test)[-_A-Za-z0-9]*
      | android                              # the SDK's well-known debug keystore password
      | System\.getenv\(.*\) | System\.getProperty\(.*\) | providers\..* | project\..* | properties\[.*\]
      | keystoreProperties\[.*\] | findProperty\(.*\)
    )$""",
    re.X | re.I,
)

NAME = r"(?:store_?pass(?:word)?|key_?pass(?:word)?|keystore_?pass(?:word)?|password|passwd|secret|api_?key|access_?token|auth_?token|private_?key)"
# NAME = value or NAME: value (quoted or bare), and CLI flags such as -storepass value.
ASSIGN = re.compile(
    r"(?i)(?<![A-Za-z0-9])[-A-Za-z0-9_.]*" + NAME + r"[A-Za-z0-9_]*[\"']?\s*[=:]\s*[\"']?(?P<v>[^\s\"'`,;)]+)"
)
FLAG = re.compile(r"(?i)(?<![A-Za-z0-9])-{1,2}(?:storepass|keypass|password|pass)\s+[\"']?(?P<v>[^\s\"'`,;)]+)")
# "Value: X" right under a heading that names a password or secret (how the old Play Store doc leaked).
VALUE_LINE = re.compile(r"^\s*Value:\s*(?P<v>\S+)\s*$")
SECRET_HEADING = re.compile(r"(?i)" + NAME)

TOKEN_RULES = [
    ("AWS access key id", re.compile(r"\bAKIA[0-9A-Z]{16}\b")),
    ("GitHub token", re.compile(r"\bgh[pousr]_[A-Za-z0-9]{36,}\b")),
    ("Stripe live key", re.compile(r"\b[sr]k_live_[A-Za-z0-9]{16,}\b")),
    ("Slack token", re.compile(r"\bxox[abprs]-[A-Za-z0-9-]{10,}\b")),
    ("Google OAuth client secret", re.compile(r"\bGOCSPX-[A-Za-z0-9_-]{20,}\b")),
]

MIN_LEN = 8
# Code that reads a value rather than holding one: config.apiKey, settings?.token,
# props.getProperty("x"), BuildConfig.KEY -- an identifier chain with `.`/`?.`, maybe a call.
CODE_REF = re.compile(r"^[A-Za-z_][A-Za-z0-9_]*(?:\??\.[A-Za-z_][A-Za-z0-9_]*)+(?:\(.*)?\??$")
PEM_BEGIN = re.compile(r"-----BEGIN (?:RSA |EC |OPENSSH |DSA |ENCRYPTED )?PRIVATE KEY-----")
KEY_BODY = re.compile(r"[A-Za-z0-9+/=]{40,}")


def _is_secret_value(v: str, quoted: bool = False) -> bool:
    v = v.strip().rstrip(".")
    if len(v) < MIN_LEN or PLACEHOLDER.match(v) or CODE_REF.match(v):
        return False
    # A code reference (config.apiKey, props.getProperty("x")) is only ever an
    # UNQUOTED expression; a quoted value shaped like one ("release2026.signing")
    # is still a literal and must be reported (review finding, 2026-12-26).
    if not quoted and CODE_REF.match(v):
        return False
    # A bare identifier with no digit or symbol is far more often a name than a password.
    return bool(re.search(r"[0-9!@#%^&*+=?~]", v))


def _quoted(m: "re.Match[str]") -> bool:
    """Did an opening quote immediately precede the captured value? (ASSIGN/FLAG stop
    at the value's end, so the closing quote is not part of the match.)"""
    whole, v = m.group(0), m.group("v")
    i = whole.rfind(v)
    return i > 0 and whole[i - 1] in "\"'"


def scan_text(text: str) -> list[tuple[int, str]]:
    found: list[tuple[int, str]] = []
    lines = text.splitlines()
    last_heading = ""
    for n, line in enumerate(lines, 1):
        if ALLOW_MARK in line:
            continue
        stripped = line.strip()
        if stripped and not stripped.startswith(("```", "Value:")):
            last_heading = stripped
        m = PEM_BEGIN.search(line)
        if m:
            # Real key material: a long base64 run after the header, on this line or the next.
            after = line[m.end():] + " " + (lines[n] if n < len(lines) else "")
            if KEY_BODY.search(after.replace("\\n", " ")):
                found.append((n, "private key block"))
        for rule, rx in TOKEN_RULES:
            if rx.search(line):
                found.append((n, rule))
        m = VALUE_LINE.match(line)
        if m and SECRET_HEADING.search(last_heading) and _is_secret_value(m.group("v")):
            found.append((n, "literal value under a password/secret heading"))
            continue
        for m in list(ASSIGN.finditer(line)) + list(FLAG.finditer(line)):
            if _is_secret_value(m.group("v"), quoted=_quoted(m)):
                found.append((n, "literal password/secret assignment"))
                break
    return found


def tracked_files() -> list[str]:
    out = subprocess.run(["git", "ls-files", "-z"], capture_output=True, check=True).stdout
    return [p for p in out.decode().split("\0") if p]


def scan_paths(paths: list[str]) -> list[str]:
    problems: list[str] = []
    for p in paths:
        name = Path(p).name
        if name.lower().endswith(KEY_FILE_SUFFIXES) and name not in KEY_FILE_ALLOW:
            problems.append(f"{p}: key material file is tracked")
            continue
        try:
            data = Path(p).read_bytes()
        except OSError:
            continue
        if b"\0" in data[:4096] or len(data) > 2_000_000:
            continue  # binary or very large
        for n, rule in scan_text(data.decode("utf-8", "replace")):
            problems.append(f"{p}:{n}: {rule}")
    return problems


def main(argv: list[str]) -> int:
    paths = argv or tracked_files()
    problems = scan_paths(paths)
    for line in problems:
        print(f"secret-scan: {line}", file=sys.stderr)
    if problems:
        print(f"secret-scan: {len(problems)} finding(s); values not shown. "
              f"Move the value to a GitHub secret or a gitignored file.", file=sys.stderr)
        return 1
    # Printed on every run, Gradle cache or not, so a cached build's output still shows the
    # scan executed rather than being skipped: this script is a plain process, never a Gradle
    # task, so it has nothing to be cached against.
    print(f"secret-scan: {len(paths)} tracked file(s) scanned, 0 finding(s)")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
