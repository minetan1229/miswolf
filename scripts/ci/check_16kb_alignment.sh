#!/usr/bin/env bash
set -euo pipefail

APK_PATH="${1:?Usage: check_16kb_alignment.sh <path-to-apk>}"

if [ ! -f "$APK_PATH" ]; then
    echo "ERROR: APK not found: $APK_PATH" >&2
    exit 1
fi

TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT

unzip -q "$APK_PATH" "lib/*" -d "$TMP_DIR" || true
SO_FILES=$(find "$TMP_DIR" -name "*.so" | sort)

if [ -z "$SO_FILES" ]; then
    echo "ERROR: No .so files found in $APK_PATH" >&2
    exit 1
fi

READELF_BIN="${LLVM_READELF:-llvm-readelf}"
if ! command -v "$READELF_BIN" >/dev/null 2>&1; then
    READELF_BIN="readelf"
fi

for so in $SO_FILES; do
    echo "Checking 16KB PT_LOAD alignment: ${so#$TMP_DIR/}"
    if ! "$READELF_BIN" -l -W "$so" | python3 -c '
import sys
bad = 0
for line in sys.stdin:
    parts = line.split()
    if parts and parts[0] == "LOAD":
        align = parts[-1]
        if int(align, 0) < 16384:
            print(f"FAIL: PT_LOAD Align={align} (< 0x4000)", file=sys.stderr)
            bad = 1
sys.exit(bad)
'; then
        exit 1
    fi
done

if command -v zipalign >/dev/null 2>&1; then
    zipalign -c -P 16 -v 4 "$APK_PATH" >/dev/null
    echo "zipalign 16KB verification: PASS"
fi

echo "check_16kb_alignment: PASS"
