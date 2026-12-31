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
DRAW_BLOCK_START_RE = re.compile(r"\b(?:onDrawBehind|onDrawWithContent|drawBehind|drawWithContent)\s*\{|\bCanvas\s*(?:\(|\{)")
UNICODE_ESCAPE_RE = re.compile(
    r"\\u([dD][89aAbB][0-9a-fA-F]{2})\\u([dD][c-fC-F][0-9a-fA-F]{2})"
    r"|\\U([0-9a-fA-F]{8})"
    r"|\\u([0-9a-fA-F]{4})"
)


def is_emoji_codepoint(cp: int) -> bool:
    return (
        cp in (0x200D, 0x20E3, 0xFE0F, 0x2934, 0x2935)
        or (0x2300 <= cp <= 0x23FF)
        or (0x2600 <= cp <= 0x27BF)
        or (0x2B00 <= cp <= 0x2BFF)
        or (0x1F000 <= cp <= 0x1FAFF)
    )


def iter_decoded_codepoints(line: str) -> list[int]:
    cps = [ord(ch) for ch in line]
    for m in UNICODE_ESCAPE_RE.finditer(line):
        if m.group(1) and m.group(2):
            hi = int(m.group(1), 16)
            lo = int(m.group(2), 16)
            cps.append(0x10000 + ((hi - 0xD800) << 10) + (lo - 0xDC00))
        elif m.group(3):
            cps.append(int(m.group(3), 16))
        elif m.group(4):
            cps.append(int(m.group(4), 16))
    return cps


def strip_comments(line: str, in_block_comment: bool, in_raw_string: bool) -> tuple[str, bool, bool]:
    out: list[str] = []
    i = 0
    n = len(line)
    in_string = False
    while i < n:
        if in_block_comment:
            end = line.find("*/", i)
            if end < 0:
                return "".join(out), True, in_raw_string
            in_block_comment = False
            i = end + 2
        elif in_raw_string:
            if line.startswith('"""', i):
                out.append('"""')
                in_raw_string = False
                i += 3
            else:
                out.append(line[i])
                i += 1
        elif in_string:
            ch = line[i]
            out.append(ch)
            if ch == "\\" and i + 1 < n:
                out.append(line[i + 1])
                i += 2
                continue
            if ch == '"':
                in_string = False
            i += 1
        else:
            if line.startswith('"""', i):
                out.append('"""')
                in_raw_string = True
                i += 3
            elif line[i] == '"':
                out.append('"')
                in_string = True
                i += 1
            elif line.startswith("//", i):
                break
            elif line.startswith("/*", i):
                in_block_comment = True
                i += 2
            else:
                out.append(line[i])
                i += 1
    return "".join(out), in_block_comment, in_raw_string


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
            lines = text.splitlines()

            # 1. Unicode emoji check across all production code & XML resources (including escapes)
            for lineno, line in enumerate(lines, start=1):
                for cp in iter_decoded_codepoints(line):
                    if is_emoji_codepoint(cp):
                        errors.append(f"[EMOJI] {rel}:{lineno}: U+{cp:04X}")

            # 2. Banned flattery words check
            for lineno, line in enumerate(lines, start=1):
                for word in banned_words:
                    if word in line:
                        errors.append(f"[FLATTERY] {rel}:{lineno}: '{word}'")

            # 3. Raw .dp/.sp, dimens.xml & DrawScope allocation checks in app/src/main
            if path.is_relative_to(APP_MAIN):
                if path.name == "dimens.xml":
                    errors.append(f"[DIMENS] {rel}: dimens.xml is forbidden (use MiswolfTokens)")
                if path.suffix == ".kt":
                    in_preview = False
                    preview_seen_brace = False
                    preview_depth = 0

                    in_block_comment = False
                    in_raw_string = False
                    in_draw_block = False
                    draw_pending_brace = False
                    draw_depth = 0

                    for lineno, line in enumerate(lines, start=1):
                        code, in_block_comment, in_raw_string = strip_comments(
                            line, in_block_comment, in_raw_string
                        )
                        stripped = code.strip()
                        opens = code.count("{")
                        closes = code.count("}")

                        # Track @Preview function scope and reset once its body closes
                        if stripped.startswith("@Preview"):
                            in_preview = True
                            preview_seen_brace = False
                            preview_depth = 0
                        if in_preview:
                            if opens > 0:
                                preview_seen_brace = True
                            preview_depth += opens - closes
                            if preview_seen_brace and preview_depth <= 0:
                                in_preview = False
                                preview_seen_brace = False
                                preview_depth = 0
                            continue

                        if not rel.endswith("MiswolfTheme.kt"):
                            for m in RAW_DP_SP_RE.finditer(code):
                                val = m.group(1)
                                if val in ("0", "0.0"):
                                    continue
                                if "Dp.Hairline" in code:
                                    continue
                                errors.append(f"[RAW_UNIT] {rel}:{lineno}: '{m.group(0)}'")

                        # Track DrawScope bodies (excluding drawWithCache pre-allocation setup)
                        if not in_draw_block:
                            if draw_pending_brace:
                                brace_pos = code.find("{")
                                if brace_pos >= 0:
                                    tail = code[brace_pos + 1:]
                                    for m in DRAW_ALLOC_RE.finditer(tail):
                                        errors.append(f"[DRAW_ALLOC] {rel}:{lineno}: '{m.group(0)}'")
                                    draw_pending_brace = False
                                    draw_depth = code[brace_pos:].count("{") - code[brace_pos:].count("}")
                                    in_draw_block = draw_depth > 0
                                    if not in_draw_block:
                                        draw_depth = 0
                                continue
                            start_match = DRAW_BLOCK_START_RE.search(code)
                            if start_match:
                                brace_pos = code.find("{", start_match.start())
                                if brace_pos >= 0:
                                    tail = code[brace_pos + 1:]
                                    for m in DRAW_ALLOC_RE.finditer(tail):
                                        errors.append(f"[DRAW_ALLOC] {rel}:{lineno}: '{m.group(0)}'")
                                    draw_depth = code[brace_pos:].count("{") - code[brace_pos:].count("}")
                                    in_draw_block = draw_depth > 0
                                    if not in_draw_block:
                                        draw_depth = 0
                                else:
                                    draw_pending_brace = True
                                continue
                        else:
                            for m in DRAW_ALLOC_RE.finditer(code):
                                errors.append(f"[DRAW_ALLOC] {rel}:{lineno}: '{m.group(0)}'")
                            draw_depth += opens - closes
                            if draw_depth <= 0:
                                in_draw_block = False
                                draw_depth = 0

    if errors:
        print("Static guardrail violations found:", file=sys.stderr)
        for err in errors:
            print("  " + err, file=sys.stderr)
        return 1

    print("check_static_guardrails: PASS (0 violations)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
