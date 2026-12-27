#!/usr/bin/env python3
"""3-tier MIT / Apache-2.0 license audit matching DD-6 §7 and .agents/rules.md §1."""

from __future__ import annotations

import json
import pathlib
import sys
import tomllib

REPO_ROOT = pathlib.Path(__file__).resolve().parents[2]
ALLOWED_LICENSES = {"MIT", "Apache-2.0"}
FORBIDDEN_KEYWORDS = ("ffmpeg", "libflac", "gpl", "lgpl", "agpl", "ofl", "bsd-3", "bsd-2", "xiph")


def main() -> int:
    errors: list[str] = []

    # Tier (a): Model manifests
    manifest_paths = list((REPO_ROOT / "contracts" / "v1" / "fixtures").glob("model_manifest_*.json"))
    models_dir = REPO_ROOT / "models"
    if models_dir.exists():
        manifest_paths.extend(models_dir.glob("*/manifest.json"))

    for mp in sorted(manifest_paths):
        data = json.loads(mp.read_text(encoding="utf-8"))
        lic = data.get("license")
        if lic not in ALLOWED_LICENSES:
            errors.append(f"[MODEL_LICENSE] {mp.relative_to(REPO_ROOT)}: disallowed license '{lic}'")

    # Tier (b): Version catalog forbidden dependency check
    toml_path = REPO_ROOT / "gradle" / "libs.versions.toml"
    toml_text = toml_path.read_text(encoding="utf-8")
    toml_lower = toml_text.lower()
    for kw in FORBIDDEN_KEYWORDS:
        if kw in toml_lower:
            errors.append(f"[FORBIDDEN_DEP] gradle/libs.versions.toml contains forbidden keyword '{kw}'")

    # Tier (c): THIRD_PARTY_NOTICES.md existence & coverage
    notices_path = REPO_ROOT / "THIRD_PARTY_NOTICES.md"
    if not notices_path.is_file():
        errors.append("[NOTICES] THIRD_PARTY_NOTICES.md is missing")
    else:
        notices_text = notices_path.read_text(encoding="utf-8")
        for required in ("Oboe", "ONNX Runtime", "Kotlin", "AndroidX", "libc++_shared.so"):
            if required not in notices_text:
                errors.append(f"[NOTICES] THIRD_PARTY_NOTICES.md missing attribution for '{required}'")

        catalog = tomllib.loads(toml_text)
        versions = catalog.get("versions", {})
        libraries = catalog.get("libraries", {})
        for alias, spec in sorted(libraries.items()):
            if isinstance(spec, str):
                module = ":".join(spec.split(":")[:2])
                version = spec.split(":")[2] if len(spec.split(":")) > 2 else ""
            else:
                module = spec.get("module", "")
                if not module and "group" in spec and "name" in spec:
                    module = f"{spec['group']}:{spec['name']}"
                ver_ref = spec.get("version", {})
                if isinstance(ver_ref, dict):
                    version = versions.get(ver_ref.get("ref", ""), "")
                elif isinstance(ver_ref, str):
                    version = ver_ref
                else:
                    version = ""
            if module and module not in notices_text:
                suffix = f":{version}" if version else ""
                errors.append(
                    f"[NOTICES] THIRD_PARTY_NOTICES.md missing module coordinate '{module}{suffix}' (catalog key '{alias}')"
                )

    if errors:
        print("License audit violations found:", file=sys.stderr)
        for err in errors:
            print("  " + err, file=sys.stderr)
        return 1

    print("check_licenses: PASS (strict MIT / Apache-2.0)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
