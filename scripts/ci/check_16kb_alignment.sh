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
    if ! "$READELF_BIN" -l "$so" | awk '
        $1 == "LOAD" {
            align = $NF
            val = strtonum(align)
            if (val < 16384) {
                printf("FAIL: PT_LOAD Align=%s (< 0x4000)\n", align) > "/dev/stderr"
                bad = 1
            }
        }
        END { exit bad }
    '; then
        exit 1
    fi
done

if command -v zipalign >/dev/null 2>&1; then
    zipalign -c -P 16 -v 4 "$APK_PATH" >/dev/null
    echo "zipalign 16KB verification: PASS"
fi

echo "check_16kb_alignment: PASS"
