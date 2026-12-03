#!/usr/bin/env python3
"""Prove the type-resolved detekt task still reports each coroutine and resource rule.

Runs :app:detektDevZapstoreDebug with the probe sources in config/detekt/type-resolved-probes and requires the
task to fail with exactly one finding per rule in the probe file, none anywhere else, and no analysis errors. A task
that stops resolving types reports nothing and passes, and one that resolves only part of the app still fires on the
probes, so both are checked here to keep either failure visible in CI.
"""
import re
import subprocess
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
REPORT = ROOT / "app/build/reports/detekt/devZapstoreDebug.xml"
PROBE = "config/detekt/type-resolved-probes/TypeResolvedDetektProbes.kt"
RULES = {"SuspendFunSwallowedCancellation", "SuspendFunInFinallySection", "MissingUseCall"}
ANALYSIS_ERRORS = re.compile(r"There were (\d+) compiler errors found during analysis")


def analysis_errors(output: str) -> int:
    """Return how many compiler errors detekt reported while resolving types, zero when it reported none."""
    return sum(int(count) for count in ANALYSIS_ERRORS.findall(output))


def findings(report: Path) -> list[tuple[str, str]]:
    """Return (file, rule) for every finding in a detekt checkstyle report."""
    tree = ET.parse(report)
    return [
        (Path(file.get("name")).as_posix(), error.get("source", "").removeprefix("detekt."))
        for file in tree.getroot()
        for error in file
    ]


def check(found: list[tuple[str, str]]) -> list[str]:
    """Return the problems with the probe run, empty when every rule fired once on the probe file only."""
    problems = []
    probe_rules = sorted(rule for path, rule in found if path.endswith(PROBE))
    if probe_rules != sorted(RULES):
        problems.append(f"probe findings {probe_rules} do not match one finding for each of {sorted(RULES)}")
    stray = sorted({f"{path}: {rule}" for path, rule in found if not path.endswith(PROBE)})
    if stray:
        problems.append("unexpected findings outside the probe file: " + ", ".join(stray))
    return problems


def main() -> int:
    """Run the probe build and report whether the gate still fires."""
    REPORT.unlink(missing_ok=True)
    command = ["./gradlew", ":app:detektDevZapstoreDebug", "-PtypeResolvedDetektProbes", *sys.argv[1:]]
    result = subprocess.run(command, cwd=ROOT, check=False, capture_output=True, text=True)
    sys.stdout.write(result.stdout)
    sys.stderr.write(result.stderr)
    errors = analysis_errors(result.stdout + result.stderr)
    if errors:
        print(f"type-resolved detekt hit {errors} analysis errors, so parts of the app went unchecked", file=sys.stderr)
        return 1
    if result.returncode == 0:
        print("type-resolved detekt passed with probe violations present", file=sys.stderr)
        return 1
    if not REPORT.exists():
        print("type-resolved detekt failed without writing its report", file=sys.stderr)
        return 1
    problems = check(findings(REPORT))
    for problem in problems:
        print(problem, file=sys.stderr)
    if not problems:
        print(f"type-resolved detekt reported each of {sorted(RULES)} on the probe file")
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())
