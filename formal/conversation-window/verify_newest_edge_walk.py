#!/usr/bin/env python3
"""Model-check NewestEdgeWalk.tla and export the graph the Kotlin replay test runs.

Checks, all with TLC from the pinned tla2tools jar:

* the fair model satisfies every invariant and Terminates;
* without fairness, Terminates fails (the liveness check is not vacuous);
* the unbounded no-drop contract fails, documenting the busy-wait bound;
* each re-injected historical defect (Mutant) violates its property;
* each reachability witness is reached, so no property holds vacuously;
* the known finding NoWaitAfterTakeover is still violated (see README.md).

The fair model's state graph, reduced to the points where the walk is
suspended, is written gzipped to the test resources. Once the walk is done
nothing it owns can change, so transitions out of Done are left out. --check
fails when the committed graph differs, so the spec and the replay test
cannot drift apart.
"""

from __future__ import annotations

import argparse
import gzip
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import urllib.request
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent
SPEC = HERE / "NewestEdgeWalk.tla"
FAIR_CFG = HERE / "NewestEdgeWalk.cfg"
GRAPH = ROOT / "app/src/test/resources/formal/NewestEdgeWalk.graph.json.gz"

TLA_VERSION = "v1.7.4"
TLA_URL = f"https://github.com/tlaplus/tlaplus/releases/download/{TLA_VERSION}/tla2tools.jar"
TLA_SHA256 = "936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88"
DEFAULT_JAR = ROOT / "build/formal" / f"tla2tools-{TLA_VERSION}.jar"

# Must match Suspended in the spec; the export asserts every other state has one successor.
SUSPENDED = {"Idle", "ReturnWait", "ReturnWake", "ReturnFfi", "PageWait", "PageFfi",
             "AwaitWait", "AwaitWake", "Done"}
EXPORTED = ["pc", "distance", "latest", "page", "guard", "waiter", "wanted", "result",
            "ghostPageAfterTakeover", "ghostReturnAfterTakeover", "ghostWaitAfterTakeover"]

# (name, cfg overrides, invariant or None for Terminates, expected outcome)
EXPECTED_FAILURES = [
    ("unfair", {"SPECIFICATION": "UnfairSpec"}, None, "liveness"),
    ("busy-wait bound", {}, "NoSilentDropUnbounded", "NoSilentDropUnbounded"),
    ("edge moves during the final return", {}, "TruthfulResultUnbounded", "TruthfulResultUnbounded"),
    ("mutant noAwait (before #4887)", {"Mutant": '"noAwait"'}, "NoSilentDrop", "NoSilentDrop"),
    ("mutant noLoadCheck", {"Mutant": '"noLoadCheck"'}, "NoPageAfterTakeover", "NoPageAfterTakeover"),
    ("mutant noGuardRecheck", {"Mutant": '"noGuardRecheck"'}, "NoReturnAfterTakeover",
     "NoReturnAfterTakeover"),
    ("finding: waits after takeover", {}, "NoWaitAfterTakeover", "NoWaitAfterTakeover"),
] + [
    (f"witness {w}", {}, w, w)
    for w in ["WitnessBusyWait", "WitnessQueuedTakeover", "WitnessPageTakeover",
              "WitnessReachedAfterWait"]
]


def sha256(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def tla_jar(explicit: str | None) -> Path:
    if explicit:
        jar = Path(explicit).resolve()
        if not jar.is_file():
            sys.exit(f"error: TLA2TOOLS_JAR does not exist: {jar}")
        return jar
    if not DEFAULT_JAR.is_file():
        DEFAULT_JAR.parent.mkdir(parents=True, exist_ok=True)
        tmp = DEFAULT_JAR.with_suffix(".part")
        with urllib.request.urlopen(TLA_URL) as response, tmp.open("wb") as out:
            shutil.copyfileobj(response, out)
        tmp.replace(DEFAULT_JAR)
    actual = sha256(DEFAULT_JAR)
    if actual != TLA_SHA256:
        DEFAULT_JAR.unlink()
        sys.exit(f"error: tla2tools {TLA_VERSION} checksum mismatch: expected {TLA_SHA256}, got {actual}")
    return DEFAULT_JAR


def config(overrides: dict[str, str], invariant: str | None) -> str:
    """The fair config with constants or the specification replaced and one property kept."""
    lines = FAIR_CFG.read_text().splitlines()
    out, section = [], None
    for line in lines:
        stripped = line.strip()
        if stripped in {"CONSTANTS", "INVARIANTS", "PROPERTY"}:
            section = stripped
            if section == "CONSTANTS":
                out.append(line)
            continue
        if stripped.startswith("SPECIFICATION"):
            out.append(f"SPECIFICATION {overrides.get('SPECIFICATION', stripped.split()[1])}")
            continue
        if section == "CONSTANTS" and "=" in stripped:
            name = stripped.split("=")[0].strip()
            out.append(f"    {name} = {overrides.get(name, stripped.split('=', 1)[1].strip())}")
    out += ["INVARIANTS", f"    {invariant}"] if invariant else ["PROPERTY", "    Terminates"]
    return "\n".join(out) + "\n"


def tlc(jar: Path, work: Path, cfg_text: str, name: str, dump: Path | None = None) -> str:
    cfg = work / f"{name}.cfg"
    cfg.write_text(cfg_text)
    command = ["java", "-XX:+UseParallelGC", "-cp", str(jar), "tlc2.TLC", "-workers", "1",
               "-deadlock", "-cleanup", "-metadir", str(work / f"{name}.states"),
               "-config", cfg.name, SPEC.name]
    if dump:
        command[5:5] = ["-dump", "dot,actionlabels", str(dump)]
    run = subprocess.run(command, cwd=work, capture_output=True, text=True)
    return run.stdout + run.stderr


def outcome(output: str) -> str:
    if "Model checking completed. No error has been found." in output:
        return "pass"
    if match := re.search(r"Invariant (\w+) is violated", output):
        return match.group(1)
    if "Temporal properties were violated" in output:
        return "liveness"
    return "error"


def parse_value(text: str):
    if text in {"TRUE", "FALSE"}:
        return text == "TRUE"
    if text.startswith('"'):
        return text[1:-1]
    return int(text)


def parse_dot(path: Path):
    states, edges = {}, []
    node = re.compile(r'^(-?\d+) \[label="(.*)"')
    edge = re.compile(r'^(-?\d+) -> (-?\d+) \[label="(\w+)"')
    for line in path.read_text().splitlines():
        if m := edge.match(line):
            edges.append((m.group(1), m.group(3), m.group(2)))
        elif m := node.match(line):
            fields = {}
            for part in m.group(2).split("\\n"):
                key, value = part.removeprefix("/\\\\ ").split(" = ", 1)
                fields[key] = parse_value(value.replace('\\"', '"'))
            states[m.group(1)] = fields
    return states, edges


def export_graph(states, edges, constants: dict[str, int]) -> str:
    """The graph between suspension points; walk steps in between are deterministic."""
    successors: dict[str, list[tuple[str, str]]] = {key: [] for key in states}
    for source, action, target in edges:
        if source != target:
            successors[source].append((action, target))

    def settle(key: str) -> str:
        while states[key]["pc"] not in SUSPENDED:
            following = {target for _, target in successors[key]}
            if len(following) != 1:
                sys.exit(f"error: walk step from {states[key]} is not deterministic")
            key = following.pop()
        return key

    def edges_from(source: str):
        for action, target in successors[source]:
            after = states[target]
            parameter = None
            if action == "ForeignDone":
                parameter = after["distance"]
            elif action == "WalkPageDone":
                parameter = after["pageFails"] == states[source]["pageFails"]
            yield action, parameter, settle(target)

    reached_by = {target for _, _, target in edges}
    roots = [key for key in states if key not in reached_by]
    seen, frontier, kept = set(roots), list(roots), []
    while frontier:
        source = frontier.pop()
        if states[source]["pc"] == "Done":
            continue
        for action, parameter, target in edges_from(source):
            kept.append((source, action, parameter, target))
            if target not in seen:
                seen.add(target)
                frontier.append(target)
    variables = sorted(states[roots[0]])
    quiescent = sorted(seen, key=lambda key: [str(states[key][v]) for v in variables])
    index = {key: i for i, key in enumerate(quiescent)}
    initial = sorted(index[key] for key in roots)
    exported = {(index[s], a, p, index[t]) for s, a, p, t in kept}
    lines = ["{",
             f'  "spec": "NewestEdgeWalk",',
             f'  "constants": {json.dumps(constants, sort_keys=True)},',
             f'  "fields": {json.dumps(EXPORTED)},',
             f'  "initial": {json.dumps(initial)},',
             '  "states": [']
    rows = [json.dumps([states[key][f] for f in EXPORTED]) for key in quiescent]
    lines += [f"    {row}," for row in rows[:-1]] + [f"    {rows[-1]}", "  ],", '  "edges": [']
    rows = [json.dumps(list(e)) for e in sorted(exported, key=lambda e: (e[0], e[1], str(e[2]), e[3]))]
    lines += [f"    {row}," for row in rows[:-1]] + [f"    {rows[-1]}", "  ]", "}"]
    return "\n".join(lines) + "\n"


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--jar", default=os.environ.get("TLA2TOOLS_JAR"))
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--write", action="store_true", help="rewrite the committed graph")
    mode.add_argument("--check", action="store_true", help="fail when the committed graph is stale")
    args = parser.parse_args()
    jar = tla_jar(args.jar)
    failures = 0
    with tempfile.TemporaryDirectory(prefix="newest-edge-walk-") as tmp:
        work = Path(tmp)
        shutil.copy(SPEC, work)
        dot = work / "graph.dot"
        output = tlc(jar, work, FAIR_CFG.read_text(), "fair", dump=dot)
        result = outcome(output)
        print(f"{'ok' if result == 'pass' else 'FAIL'}: fair model ({result})")
        if result != "pass":
            print(output)
            return 1
        for name, overrides, invariant, expected in EXPECTED_FAILURES:
            output = tlc(jar, work, config(overrides, invariant), re.sub(r"\W+", "-", name))
            result = outcome(output)
            ok = result == expected
            failures += not ok
            print(f"{'ok' if ok else 'FAIL'}: {name} (expected {expected}, got {result})")
            if result == "error":
                print(output)
        constants = {}
        for line in FAIR_CFG.read_text().splitlines():
            if m := re.match(r"\s+(\w+) = (\d+)$", line):
                constants[m.group(1)] = int(m.group(2))
        graph = export_graph(*parse_dot(dot), constants)
    if args.write:
        GRAPH.parent.mkdir(parents=True, exist_ok=True)
        GRAPH.write_bytes(gzip.compress(graph.encode(), mtime=0))
        print(f"wrote {GRAPH.relative_to(ROOT)}")
    elif args.check and (not GRAPH.is_file() or gzip.decompress(GRAPH.read_bytes()).decode() != graph):
        print(f"FAIL: {GRAPH.relative_to(ROOT)} is stale; rerun with --write")
        failures += 1
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
