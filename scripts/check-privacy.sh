#!/usr/bin/env bash
set -euo pipefail

ROOT="$(git rev-parse --show-toplevel 2>/dev/null || (cd "$(dirname "$0")/.." && pwd))"
cd "$ROOT"

FAIL=0

# Gather tracked files (or all non-gitignored files if repo has no commits yet)
if git rev-parse --is-inside-work-tree >/dev/null 2>&1; then
  FILES=$(git ls-files --cached --others --exclude-standard)
else
  FILES=$(find . -maxdepth 4 -type f -not -path './.git/*')
fi

# 1. Block forbidden file extensions / names
while IFS= read -r f; do
  [[ -z "$f" ]] && continue
  case "$f" in
    *.p12|*.jks|*.keystore|*.pem|*.key|*.apk|*.png|*.jpg|*.jpeg|*.mp4|*/pass|pass|config.json|*/config.json|local.env|*/local.env|*_cache.json)
      echo "[FAIL] Forbidden sensitive/binary file detected: $f"
      FAIL=1
      ;;
  esac
done <<< "$FILES"

# 2. Scan text content for real Tailscale IPs, RFC1918 LAN IPs, /Users/<name>, or secrets
SCAN_FILES=$(echo "$FILES" | grep -v '^scripts/check-privacy.sh$' || true)
if [[ -n "$SCAN_FILES" ]]; then
  # Real Tailscale 100.64-127.x.y IPv4 (ignore 100.64.0.0/10 documentation CIDR)
  if echo "$SCAN_FILES" | xargs grep -nE '\b100\.(6[4-9]|[7-9][0-9]|1[01][0-9]|12[0-7])\.[0-9]{1,3}\.[0-9]{1,3}\b' | grep -v '100\.64\.0\.0/10' >/dev/null 2>&1; then
    echo "[FAIL] Possible real Tailscale IPv4 found:"
    echo "$SCAN_FILES" | xargs grep -nE '\b100\.(6[4-9]|[7-9][0-9]|1[01][0-9]|12[0-7])\.[0-9]{1,3}\.[0-9]{1,3}\b' | grep -v '100\.64\.0\.0/10'
    FAIL=1
  fi

  # Real 192.168.x.y or 10.x.y.z IPv4
  if echo "$SCAN_FILES" | xargs grep -nE '\b(192\.168\.[0-9]{1,3}\.[0-9]{1,3}|10\.[0-9]{1,3}\.[0-9]{1,3}\.[0-9]{1,3})\b' >/dev/null 2>&1; then
    echo "[FAIL] Possible private LAN IPv4 found:"
    echo "$SCAN_FILES" | xargs grep -nE '\b(192\.168\.[0-9]{1,3}\.[0-9]{1,3}|10\.[0-9]{1,3}\.[0-9]{1,3}\.[0-9]{1,3})\b'
    FAIL=1
  fi

  # Local macOS/Linux user home paths
  if echo "$SCAN_FILES" | xargs grep -nE '/Users/[A-Za-z0-9._-]+' >/dev/null 2>&1; then
    echo "[FAIL] Personal /Users/<username> path found:"
    echo "$SCAN_FILES" | xargs grep -nE '/Users/[A-Za-z0-9._-]+'
    FAIL=1
  fi

  # 48-char hex keys or sync token patterns (excluding placeholders like XXXXX-XXXXX)
  if echo "$SCAN_FILES" | xargs grep -nE '\b[a-f0-9]{48}\b' >/dev/null 2>&1; then
    echo "[FAIL] Possible 48-char hex secret key found:"
    echo "$SCAN_FILES" | xargs grep -nE '\b[a-f0-9]{48}\b'
    FAIL=1
  fi

  if echo "$SCAN_FILES" | xargs grep -nE '\b[23456789ABCDEFGHJKLMNPQRSTUVWXYZ]{5}-[23456789ABCDEFGHJKLMNPQRSTUVWXYZ]{5}\b' | grep -v 'XXXXX-XXXXX' >/dev/null 2>&1; then
    echo "[FAIL] Possible real sync token found:"
    echo "$SCAN_FILES" | xargs grep -nE '\b[23456789ABCDEFGHJKLMNPQRSTUVWXYZ]{5}-[23456789ABCDEFGHJKLMNPQRSTUVWXYZ]{5}\b' | grep -v 'XXXXX-XXXXX'
    FAIL=1
  fi

  # Private key headers
  if echo "$SCAN_FILES" | xargs grep -nE 'BEGIN (RSA |EC |OPENSSH )?PRIVATE KEY' >/dev/null 2>&1; then
    echo "[FAIL] Private key block found!"
    FAIL=1
  fi
fi

if [[ "$FAIL" -ne 0 ]]; then
  echo "Privacy check FAILED. Aborting."
  exit 1
fi

echo "Privacy check PASSED (0 leaks detected)."
