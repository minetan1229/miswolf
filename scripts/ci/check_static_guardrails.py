#!/usr/bin/env python3
"""Static UI & copy guardrails matching DD-6 §7."""

from __future__ import annotations

import pathlib
import re
import sys

REPO_ROOT = pathlib.Path(__file__).resolve().parents[2]
APP_MAIN = REPO_ROOT / "app" / "src" / "main"
BANNED_FILE = REPO_ROOT / "config" / "lint" / "banned_flattery_words.txt"

RAW_DP_SP_RE = re.compile(r"(?<![A-Za-z0-9_])(\d+(?:\.\d+)?)\.(dp|sp)\b|\b(Dp|TextUnit)\s*\(")
DRAW_ALLOC_RE = re.compile(r"\b(Paint|Path|Rect)\s*\(|\b(PathEffect|Brush)\.")


def is_emoji_codepoint(cp: int) -> bool:
    return (
        cp in (0x200D, 0x20E3, 0xFE0F, 0x2934, 0x2935)
        or (0x2300 <= cp <= 0x23FF)
        or (0x2600 <= cp <= 0x27BF)
        or (0x2B00 <= cp <= 0x2BFF)
        or (0x1F000 <= cp <= 0x1FAFF)
    )


def main() -> int:
    errors: list[str] = []
    banned_words = [
        line.strip()
        for line in BANNED_FILE.read_text(encoding="utf-8").splitlines()
        if line.strip() and not line.strip().startswith("#")
    ]

    scan_dirs = [
        APP_MAIN,
        REPO_ROOT / "core-domain" / "src" / "main",
        REPO_ROOT / "ml-separation" / "src" / "main",
    ]

    for root in scan_dirs:
        if not root.exists():
            continue
        for path in sorted(root.rglob("*")):
            if not path.is_file() or path.suffix not in (".kt", ".java", ".xml"):
                continue
            rel = path.relative_to(REPO_ROOT).as_posix()
            text = path.read_text(encoding="utf-8")

            # 1. Unicode emoji check across all production code & XML resources
            for lineno, line in enumerate(text.splitlines(), start=1):
                for ch in line:
                    if is_emoji_codepoint(ord(ch)):
                        errors.append(f"[EMOJI] {rel}:{lineno}: U+{ord(ch):04X}")

            # 2. Banned flattery words check
            for lineno, line in enumerate(text.splitlines(), start=1):
                for word in banned_words:
                    if word in line:
                        errors.append(f"[FLATTERY] {rel}:{lineno}: '{word}'")

            # 3. Raw .dp/.sp & dimens.xml check in app/src/main
            if path.is_relative_to(APP_MAIN):
                if path.name == "dimens.xml":
                    errors.append(f"[DIMENS] {rel}: dimens.xml is forbidden (use MiswolfTokens)")
                if path.suffix == ".kt" and not rel.endswith("MiswolfTheme.kt"):
                    in_preview = False
                    for lineno, line in enumerate(text.splitlines(), start=1):
                        stripped = line.strip()
                        if stripped.startswith("@Preview"):
                            in_preview = True
                        if in_preview:
                            continue
                        for m in RAW_DP_SP_RE.finditer(line):
                            val = m.group(1)
                            if val in ("0", "0.0"):
                                continue
                            if "Dp.Hairline" in line:
                                continue
                            errors.append(f"[RAW_UNIT] {rel}:{lineno}: '{m.group(0)}'")

    if errors:
        print("Static guardrail violations found:", file=sys.stderr)
        for err in errors:
            print("  " + err, file=sys.stderr)
        return 1

    print("check_static_guardrails: PASS (0 violations)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
