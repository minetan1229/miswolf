#!/usr/bin/env bash
set -euo pipefail

APK_PATH="${1:?Usage: check_16kb_alignment.sh <path-to-apk>}"

if [ ! -f "$APK_PATH" ]; then
    echo "ERROR: APK not found: $APK_PATH" >&2
    exit 1
fi

TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT

if ! unzip -q "$APK_PATH" "lib/*" -d "$TMP_DIR"; then
    echo "ERROR: Failed to extract lib/* from $APK_PATH (missing native libs or corrupt APK)" >&2
    exit 1
fi

mapfile -t SO_FILES < <(find "$TMP_DIR" -name "*.so" | sort)

if [ "${#SO_FILES[@]}" -eq 0 ]; then
    echo "ERROR: No .so files found in $APK_PATH" >&2
    exit 1
fi

READELF_BIN="${LLVM_READELF:-llvm-readelf}"
if ! command -v "$READELF_BIN" >/dev/null 2>&1; then
    READELF_BIN="readelf"
fi

for so in "${SO_FILES[@]}"; do
    echo "Checking 16KB PT_LOAD alignment: ${so#"$TMP_DIR"/}"
    if ! "$READELF_BIN" -l -W "$so" | python3 -c '
import sys
bad = 0
load_count = 0
for line in sys.stdin:
    parts = line.split()
    if parts and parts[0] == "LOAD":
        load_count += 1
        align_str = parts[-1]
        align = int(align_str, 0)
        is_pow2 = align > 0 and (align & (align - 1)) == 0
        if align < 16384 or not is_pow2:
            print(f"FAIL: PT_LOAD Align={align_str} (must be power-of-two >= 0x4000)", file=sys.stderr)
            bad = 1
if load_count == 0:
    print("FAIL: No PT_LOAD segments found in ELF", file=sys.stderr)
    bad = 1
sys.exit(bad)
'; then
        exit 1
    fi
done

if command -v zipalign >/dev/null 2>&1; then
    zipalign -c -P 16 -v 4 "$APK_PATH" >/dev/null
    echo "zipalign 16KB verification: PASS"
elif [ "${MISWOLF_REQUIRE_ZIPALIGN:-0}" = "1" ]; then
    echo "ERROR: zipalign is required (MISWOLF_REQUIRE_ZIPALIGN=1) but not found in PATH" >&2
    exit 1
else
    echo "WARN: zipalign not found in PATH; skipping APK zipalign check (set MISWOLF_REQUIRE_ZIPALIGN=1 to enforce)" >&2
fi

echo "check_16kb_alignment: PASS"
