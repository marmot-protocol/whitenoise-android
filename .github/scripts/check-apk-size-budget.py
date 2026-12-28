#!/usr/bin/env python3
"""Enforce measured growth budgets for signed arm64 staging and production APKs.

This checks the complete APK file, including ZIP/signing overhead. It does not
measure installed size or prove that the staging media transport accepts it.
"""
from __future__ import annotations

import argparse
import json
from pathlib import Path
import re
import stat
import sys
import zipfile
import zlib

MIB = 1024 * 1024
MAX_GROWTH_PERCENT = 200
# The in-app updater refuses larger APKs: MAX_APK_BYTES in AppSelfUpdateDownloader.kt.
MAX_PRODUCTION_APK_BYTES = 256 * MIB
FLAVORS = {"staging", "production"}
DEFAULT_CONFIG = Path(__file__).resolve().parents[2] / "config/apk-size-budgets.json"


def read_json_object(pairs: list[tuple]) -> dict:
    """Reject duplicate policy fields rather than silently using the last value."""
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError(f"Duplicate APK budget field: {key}")
        result[key] = value
    return result


def load_budget(path: Path, flavor: str) -> dict:
    """Require both release budgets and limits derived from their measured bases."""
    if flavor not in FLAVORS:
        raise ValueError(f"Unknown APK budget flavor: {flavor}")
    config = json.loads(path.read_text(encoding="utf-8"), object_pairs_hook=read_json_object)
    if not isinstance(config, dict) or type(config.get("schema")) is not int or config["schema"] != 1:
        raise ValueError("Unsupported APK budget schema")
    budgets = config.get("budgets")
    if not isinstance(budgets, dict) or set(budgets) != FLAVORS:
        raise ValueError("APK budgets must name staging and production")
    for name, budget in budgets.items():
        if not isinstance(budget, dict) or not isinstance(budget.get("baseline"), dict):
            raise ValueError(f"Missing measured baseline for {name}")
        baseline = budget["baseline"].get("apk_bytes")
        growth = budget.get("growth_percent")
        maximum = budget.get("max_apk_bytes")
        if type(baseline) is not int or baseline <= 0:
            raise ValueError(f"Invalid measured APK bytes for {name}")
        if type(growth) is not int or not 0 <= growth <= MAX_GROWTH_PERCENT:
            raise ValueError(f"Invalid growth percentage for {name}")
        if type(maximum) is not int or maximum <= 0:
            raise ValueError(f"Invalid APK byte budget for {name}")
        # Apply the allowance in integer bytes, then round up to a whole MiB.
        expected = ((baseline * (100 + growth) + 100 * MIB - 1) // (100 * MIB)) * MIB
        if maximum != expected:
            raise ValueError(f"APK budget for {name} must be {expected} bytes from its baseline and allowance")
        if name == "production" and maximum > MAX_PRODUCTION_APK_BYTES:
            raise ValueError(f"Production APK budget exceeds the in-app updater limit of {MAX_PRODUCTION_APK_BYTES} bytes")
    return budgets[flavor]


def check_apk(apk: Path, flavor: str, budget: dict) -> int:
    """Reject invalid APKs and files exceeding the selected inclusive byte limit."""
    if not stat.S_ISREG(apk.lstat().st_mode):
        raise ValueError(f"APK must be a regular non-symlink file: {apk}")
    with apk.open("rb") as stream:
        actual = apk.stat().st_size
        maximum = budget["max_apk_bytes"]
        if actual > maximum:
            raise ValueError(
                f"{flavor} APK is {actual} bytes; budget is {maximum} bytes; "
                f"over by {actual - maximum} bytes. Inspect the component size report and "
                "docs/apk-size-budgets.md before proposing a new baseline."
            )
        with zipfile.ZipFile(stream) as archive:
            names = archive.namelist()
            if len(names) != len(set(names)):
                raise ValueError("APK contains duplicate ZIP entries")
            if not {"AndroidManifest.xml", "classes.dex"}.issubset(names):
                raise ValueError("APK must contain AndroidManifest.xml and classes.dex")
            native = [name for name in names if re.fullmatch(r"lib/[^/]+/[^/]+\.so", name)]
            if (
                "lib/arm64-v8a/libmarmot_uniffi.so" not in native
                or {name.split("/")[1] for name in native} != {"arm64-v8a"}
            ):
                raise ValueError("APK must contain MarmotKit and only arm64-v8a native libraries")
            corrupt = archive.testzip()
            if corrupt is not None:
                raise ValueError(f"APK contains a corrupt ZIP entry: {corrupt}")
    return actual


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("--flavor", required=True, choices=sorted(FLAVORS))
    parser.add_argument("--config", type=Path, default=DEFAULT_CONFIG)
    args = parser.parse_args(argv)
    try:
        budget = load_budget(args.config, args.flavor)
        actual = check_apk(args.apk, args.flavor, budget)
    except (OSError, ValueError, RuntimeError, EOFError, zipfile.BadZipFile, zlib.error) as error:
        print(f"APK size budget failed: {error}", file=sys.stderr)
        return 1
    maximum = budget["max_apk_bytes"]
    print(f"{args.flavor} APK size budget passed: {actual} / {maximum} bytes "
          f"({maximum - actual} bytes remaining)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
