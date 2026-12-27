#!/usr/bin/env python3
"""Static Accessibility (WCAG 2.1 AA) & Color Vision Deficiency (CVD) guardrail.

Stdlib-only verification script for Miswolf:
1. Parses exact hex colors and `touchTargetMin` from MiswolfTheme.kt.
2. Verifies `touchTargetMin >= 48.dp`.
3. Verifies WCAG 2.1 AA contrast ratios using sRGB relative luminance:
   - Normal text pairs (>= 4.5:1):
     ink / canvas, inkMuted / canvas, inkMuted / surface, brand / canvas, alert / alertBg, ink / alertBg
   - Stage / UI graphic pairs (>= 3.0:1):
     voiceHitLine (stagePitchWhite), karaokeHit (stageGold),
     nuanceMarker (stageGuideBlue), voiceMissLine (stageAlertCoral) on stageBg
4. Runs linear-RGB CVD simulation (Deuteranopia, Protanopia, Tritanopia)
   using Machado et al. (2009) severity=1.0 matrices and verifies >= 3.0:1 contrast for:
   - karaokeHit vs stageBg
   - voiceMissLine vs stageBg
   - voiceHitLine vs stageBg
   - brand vs canvas
5. Inspects all 7 `app/src/main/res/drawable/illus_*.xml` vector drawables:
   - All 7 expected files exist
   - viewportWidth="320" and viewportHeight="180"
   - Fewer than 25 <path> elements each
   - Foreground stroke/fill colors (composited over background via sRGB SRC_OVER
     including fillAlpha/strokeAlpha and #AARRGGBB alpha byte) meet >= 3.0:1
     contrast against background (#FEF3F2 for illus_vocal_rest.xml, #101820 for the other 6).
     Background rect fills / matching dark knockout halos and decorative
     guideBarFill (#2B3E52, outlined by #6E8FAE) are documented exclusions.

Zero external dependencies (Python 3 stdlib only). MIT / Apache-2.0 compatible.
"""

from __future__ import annotations

import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

ANDROID_NS = "{http://schemas.android.com/apk/res/android}"

REPO_ROOT = Path(__file__).resolve().parents[2]
THEME_FILE = REPO_ROOT / "app/src/main/kotlin/com/miswolf/app/ui/theme/MiswolfTheme.kt"
DRAWABLE_DIR = REPO_ROOT / "app/src/main/res/drawable"

EXPECTED_ILLUSTRATIONS = {
    "illus_vocal_rest.xml": "#FEF3F2",
    "illus_pitch_landing.xml": "#101820",
    "illus_pitch_register.xml": "#101820",
    "illus_tail_sustain.xml": "#101820",
    "illus_rhythm_pocket.xml": "#101820",
    "illus_dynamics_core.xml": "#101820",
    "illus_expression_nuance.xml": "#101820",
}

# Linear-RGB CVD simulation matrices (Machado et al. (2009), severity = 1.0)
CVD_MATRICES: dict[str, tuple[tuple[float, float, float], ...]] = {
    "Protanopia": (
        (0.152286, 1.052583, -0.204868),
        (0.114503, 0.786281, 0.099216),
        (-0.003882, -0.048116, 1.051998),
    ),
    "Deuteranopia": (
        (0.367322, 0.860646, -0.227968),
        (0.280085, 0.672501, 0.047413),
        (-0.011820, 0.042940, 0.968881),
    ),
    "Tritanopia": (
        (1.255528, -0.076749, -0.178779),
        (-0.078411, 0.930809, 0.147602),
        (0.004733, 0.691367, 0.303900),
    ),
}


def hex_to_rgba(hex_color: str) -> tuple[int, int, int, float]:
    h = hex_color.strip().lstrip("#").upper()
    if len(h) == 8:
        a = int(h[0:2], 16) / 255.0
        h = h[2:]
    elif len(h) == 6:
        a = 1.0
    else:
        raise ValueError(f"Invalid hex color: {hex_color}")
    return int(h[0:2], 16), int(h[2:4], 16), int(h[4:6], 16), a


def hex_to_rgb(hex_color: str) -> tuple[int, int, int]:
    r, g, b, _ = hex_to_rgba(hex_color)
    return r, g, b


def composite_src_over_srgb(
    fg_rgb: tuple[int, int, int], alpha: float, bg_rgb: tuple[int, int, int]
) -> tuple[int, int, int]:
    a = min(1.0, max(0.0, alpha))
    return (
        round(fg_rgb[0] * a + bg_rgb[0] * (1.0 - a)),
        round(fg_rgb[1] * a + bg_rgb[1] * (1.0 - a)),
        round(fg_rgb[2] * a + bg_rgb[2] * (1.0 - a)),
    )


def srgb_channel_to_linear(channel_255: int) -> float:
    c = channel_255 / 255.0
    return c / 12.92 if c <= 0.04045 else ((c + 0.055) / 1.055) ** 2.4


def rgb_to_linear_rgb(rgb: tuple[int, int, int]) -> tuple[float, float, float]:
    r, g, b = rgb
    return (
        srgb_channel_to_linear(r),
        srgb_channel_to_linear(g),
        srgb_channel_to_linear(b),
    )


def hex_to_linear_rgb(hex_color: str) -> tuple[float, float, float]:
    return rgb_to_linear_rgb(hex_to_rgb(hex_color))


def relative_luminance_linear(rgb: tuple[float, float, float]) -> float:
    r, g, b = rgb
    return 0.2126 * r + 0.7152 * g + 0.0722 * b


def contrast_ratio_linear(
    rgb1: tuple[float, float, float], rgb2: tuple[float, float, float]
) -> float:
    l1 = relative_luminance_linear(rgb1)
    l2 = relative_luminance_linear(rgb2)
    lighter, darker = (l1, l2) if l1 >= l2 else (l2, l1)
    return (lighter + 0.05) / (darker + 0.05)


def contrast_ratio_hex(fg_hex: str, bg_hex: str) -> float:
    return contrast_ratio_linear(hex_to_linear_rgb(fg_hex), hex_to_linear_rgb(bg_hex))


def simulate_cvd_linear(
    rgb: tuple[float, float, float], matrix: tuple[tuple[float, float, float], ...]
) -> tuple[float, float, float]:
    r, g, b = rgb
    out = []
    for row in matrix:
        val = row[0] * r + row[1] * g + row[2] * b
        out.append(min(1.0, max(0.0, val)))
    return (out[0], out[1], out[2])


def parse_theme(theme_path: Path) -> tuple[dict[str, str], float | None]:
    text = theme_path.read_text(encoding="utf-8")
    colors: dict[str, str] = {}
    for m in re.finditer(r"val\s+(\w+)\s*:\s*Color\s*=\s*Color\(0x([0-9A-Fa-f]{8})\)", text):
        name = m.group(1)
        argb = m.group(2).upper()
        colors[name] = f"#{argb[2:]}"

    touch_match = re.search(
        r"val\s+touchTargetMin\s*:\s*Dp\s*=\s*([0-9]+(?:\.[0-9]+)?)\.dp", text
    )
    touch_target_min = float(touch_match.group(1)) if touch_match else None
    return colors, touch_target_min


def check_theme_tokens(
    colors: dict[str, str], touch_target_min: float | None, errors: list[str]
) -> None:
    print("[1/4] Checking touch target minimum")
    if touch_target_min is None:
        errors.append("Missing `touchTargetMin` token in MiswolfTheme.kt")
    elif touch_target_min < 48.0:
        errors.append(f"touchTargetMin is {touch_target_min}.dp (< 48.0.dp)")
    else:
        print(f"  PASS: touchTargetMin = {touch_target_min:.1f}.dp (>= 48.0.dp)")

    # Map semantic aliases expected by design docs to actual MiswolfColors property names
    def pick(*names: str) -> str:
        for n in names:
            if n in colors:
                return colors[n]
        raise KeyError(f"None of color tokens {names} found in MiswolfTheme.kt")

    paper = pick("paper", "canvas")
    surface = pick("surface")
    ink = pick("ink")
    ink_muted = pick("inkMuted")
    brand = pick("brand")
    alert = pick("alert")
    alert_bg = pick("alertBg")
    stage_bg = pick("stageBg")
    stage_pitch_white = pick("stagePitchWhite", "voiceHitLine")
    stage_gold = pick("stageGold", "karaokeHit")
    stage_guide_blue = pick("stageGuideBlue", "nuanceMarker")
    stage_alert_coral = pick("stageAlertCoral", "voiceMissLine")

    print("[2/4] Checking WCAG 2.1 AA contrast ratios")
    contrast_checks = [
        ("ink on canvas(paper)", ink, paper, 4.5),
        ("inkMuted on canvas(paper)", ink_muted, paper, 4.5),
        ("inkMuted on surface", ink_muted, surface, 4.5),
        ("brand on canvas(paper)", brand, paper, 4.5),
        ("alert on alertBg", alert, alert_bg, 4.5),
        ("ink on alertBg", ink, alert_bg, 4.5),
        ("voiceHitLine(stagePitchWhite) on stageBg", stage_pitch_white, stage_bg, 3.0),
        ("karaokeHit(stageGold) on stageBg", stage_gold, stage_bg, 3.0),
        ("nuanceMarker(stageGuideBlue) on stageBg", stage_guide_blue, stage_bg, 3.0),
        ("voiceMissLine(stageAlertCoral) on stageBg", stage_alert_coral, stage_bg, 3.0),
    ]
    for label, fg, bg, threshold in contrast_checks:
        ratio = contrast_ratio_hex(fg, bg)
        status = "PASS" if ratio >= threshold else "FAIL"
        print(f"  {status}: {label} ({fg} vs {bg}) = {ratio:.2f}:1 (>= {threshold:.1f}:1)")
        if ratio < threshold:
            errors.append(
                f"WCAG contrast failure: {label} ({fg} vs {bg}) = {ratio:.2f}:1 < {threshold:.1f}:1"
            )

    print("[3/4] Checking CVD simulation contrast (Protanopia / Deuteranopia / Tritanopia)")
    cvd_pairs = [
        ("karaokeHit(stageGold) vs stageBg", stage_gold, stage_bg, 3.0),
        ("voiceMissLine(stageAlertCoral) vs stageBg", stage_alert_coral, stage_bg, 3.0),
        ("voiceHitLine(stagePitchWhite) vs stageBg", stage_pitch_white, stage_bg, 3.0),
        ("brand vs canvas(paper)", brand, paper, 3.0),
    ]
    for cvd_name, matrix in CVD_MATRICES.items():
        for label, fg, bg, threshold in cvd_pairs:
            sim_fg = simulate_cvd_linear(hex_to_linear_rgb(fg), matrix)
            sim_bg = simulate_cvd_linear(hex_to_linear_rgb(bg), matrix)
            ratio = contrast_ratio_linear(sim_fg, sim_bg)
            status = "PASS" if ratio >= threshold else "FAIL"
            print(f"  {status}: [{cvd_name}] {label} = {ratio:.2f}:1 (>= {threshold:.1f}:1)")
            if ratio < threshold:
                errors.append(
                    f"CVD contrast failure ({cvd_name}): {label} = {ratio:.2f}:1 < {threshold:.1f}:1"
                )


def _parse_alpha_attr(value: str | None) -> float:
    if value is None:
        return 1.0
    try:
        return min(1.0, max(0.0, float(value.strip())))
    except ValueError:
        return 1.0


def check_illustrations(colors: dict[str, str], errors: list[str]) -> None:
    print("[4/4] Checking 7 drawable illustrations (illus_*.xml)")
    guide_bar_fill = colors.get("guideBarFill", "#2B3E52").upper()

    for filename, expected_bg in sorted(EXPECTED_ILLUSTRATIONS.items()):
        path = DRAWABLE_DIR / filename
        if not path.is_file():
            print(f"  FAIL: {filename} (missing file)")
            errors.append(f"Missing illustration drawable: {path}")
            continue

        file_ok = True
        try:
            with path.open("rb") as fh:
                tree = ET.parse(fh)
        except ET.ParseError as exc:
            print(f"  FAIL: {filename} (XML parse error: {exc})")
            errors.append(f"{filename}: XML parse error: {exc}")
            continue

        root = tree.getroot()
        vw = root.attrib.get(f"{ANDROID_NS}viewportWidth")
        vh = root.attrib.get(f"{ANDROID_NS}viewportHeight")
        if vw != "320" or vh != "180":
            file_ok = False
            errors.append(
                f"{filename}: invalid viewport {vw}x{vh} (expected 320x180)"
            )

        paths = root.findall(".//path")
        path_count = len(paths)
        if path_count >= 25:
            file_ok = False
            errors.append(f"{filename}: {path_count} <path> elements (must be < 25)")

        bg_rgb = hex_to_rgb(expected_bg)
        bg_linear = rgb_to_linear_rgb(bg_rgb)
        fg_colors_checked: dict[str, float] = {}
        for p in paths:
            path_data = p.attrib.get(f"{ANDROID_NS}pathData", "")
            norm_path_data = re.sub(r"\s+", "", path_data).upper()
            fill_raw = p.attrib.get(f"{ANDROID_NS}fillColor")
            fill_alpha = _parse_alpha_attr(p.attrib.get(f"{ANDROID_NS}fillAlpha"))
            stroke_raw = p.attrib.get(f"{ANDROID_NS}strokeColor")
            stroke_alpha = _parse_alpha_attr(p.attrib.get(f"{ANDROID_NS}strokeAlpha"))

            is_bg_rect = norm_path_data == "M0,0H320V180H0Z"
            for color_raw, attr_alpha in ((fill_raw, fill_alpha), (stroke_raw, stroke_alpha)):
                if not color_raw or not color_raw.startswith("#"):
                    continue
                fg_r, fg_g, fg_b, hex_alpha = hex_to_rgba(color_raw)
                norm = f"#{fg_r:02X}{fg_g:02X}{fg_b:02X}"
                effective_alpha = hex_alpha * attr_alpha
                # Ignore background rect fill and matching knockout halo strokes
                if is_bg_rect or norm == expected_bg.upper():
                    continue
                # Decorative low-contrast grid / guide-bar interior fill (outlined by #6E8FAE)
                if norm == guide_bar_fill:
                    continue
                comp_rgb = composite_src_over_srgb((fg_r, fg_g, fg_b), effective_alpha, bg_rgb)
                key = f"{norm}@{effective_alpha:.2f}"
                if key not in fg_colors_checked:
                    ratio = contrast_ratio_linear(rgb_to_linear_rgb(comp_rgb), bg_linear)
                    fg_colors_checked[key] = ratio
                    if ratio < 3.0:
                        file_ok = False
                        errors.append(
                            f"{filename}: color {norm} (alpha={effective_alpha:.2f}, composited #{comp_rgb[0]:02X}{comp_rgb[1]:02X}{comp_rgb[2]:02X}) "
                            f"vs bg {expected_bg} = {ratio:.2f}:1 (< 3.0:1)"
                        )

        min_ratio = min(fg_colors_checked.values()) if fg_colors_checked else 0.0
        status = "PASS" if file_ok else "FAIL"
        print(
            f"  {status}: {filename} ({path_count} paths, {vw}x{vh}, bg={expected_bg}, "
            f"min fg contrast={min_ratio:.2f}:1 across {len(fg_colors_checked)} color/alpha pairs)"
        )


def main() -> int:
    if not THEME_FILE.is_file():
        print(f"ERROR: Theme file not found: {THEME_FILE}", file=sys.stderr)
        return 1

    errors: list[str] = []
    colors, touch_target_min = parse_theme(THEME_FILE)
    check_theme_tokens(colors, touch_target_min, errors)
    check_illustrations(colors, errors)

    if errors:
        print("\nFAIL: A11y / CVD guardrail violations detected:", file=sys.stderr)
        for err in errors:
            print(f"  - {err}", file=sys.stderr)
        return 1

    print("\nOK: All A11y, WCAG 2.1 AA, CVD, and illustration checks passed.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
