#!/usr/bin/env bash
# lint_workflows.sh — run a pinned actionlint release over every .github/workflows/*.yml file.
# Downloads the binary to .tools/ (gitignored) on first run; reuses it afterwards. Exit 0 = clean.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."

VERSION="1.7.9"
TOOLS_DIR=".tools/actionlint-${VERSION}"
BIN="${TOOLS_DIR}/actionlint"

case "$(uname -s)" in
  Linux) os="linux" ;;
  Darwin) os="darwin" ;;
  *) echo "lint_workflows: unsupported OS $(uname -s)" >&2; exit 1 ;;
esac
case "$(uname -m)" in
  x86_64|amd64) arch="amd64" ;;
  arm64|aarch64) arch="arm64" ;;
  *) echo "lint_workflows: unsupported arch $(uname -m)" >&2; exit 1 ;;
esac

declare -A SHA256SUMS=(
  [linux_amd64]="233b280d05e100837f4af1433c7b40a5dcb306e3aa68fb4f17f8a7f45a7df7b4"
  [linux_arm64]="6b82a3b8c808bf1bcd39a95aced22fc1a026eef08ede410f81e274af8deadbbc"
  [darwin_amd64]="f89a910e90e536f60df7c504160247db01dd67cab6f08c064c1c397b76c91a79"
  [darwin_arm64]="855e49e823fc68c6371fd6967e359cde11912d8d44fed343283c8e6e943bd789"
)
asset="${os}_${arch}"
sum="${SHA256SUMS[$asset]:?lint_workflows: no pinned checksum for ${asset}}"

# macOS has no sha256sum; fall back to the BSD/macOS shasum equivalent.
verify_sha256() {
  if command -v sha256sum >/dev/null 2>&1; then
    echo "$1  $2" | sha256sum -c -
  else
    echo "$1  $2" | shasum -a 256 -c -
  fi
}

if [ ! -x "$BIN" ]; then
  mkdir -p "$TOOLS_DIR"
  tmp="$(mktemp -d)"
  curl -fsSL -o "$tmp/actionlint.tar.gz" \
    "https://github.com/rhysd/actionlint/releases/download/v${VERSION}/actionlint_${VERSION}_${asset}.tar.gz"
  verify_sha256 "$sum" "$tmp/actionlint.tar.gz"
  tar xzf "$tmp/actionlint.tar.gz" -C "$TOOLS_DIR" actionlint
  rm -rf "$tmp"
fi

"$BIN" -color .github/workflows/*.yml
