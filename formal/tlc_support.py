"""Shared runner support for the TLA+ models under formal/.

Each model's verify_*.py script describes its spec, expected failures and
graph export; this module pins TLC, runs it, parses its state graph and
writes or checks the gzipped graph the model's Kotlin replay test reads.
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
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Callable

ROOT = Path(__file__).resolve().parent.parent

TLA_VERSION = "v1.7.4"
TLA_URL = f"https://github.com/tlaplus/tlaplus/releases/download/{TLA_VERSION}/tla2tools.jar"
TLA_SHA256 = "936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88"
DEFAULT_JAR = ROOT / "build/formal" / f"tla2tools-{TLA_VERSION}.jar"

State = dict[str, Any]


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
        # Each run downloads to its own file, so two runners sharing the cache never rename the same one.
        with tempfile.NamedTemporaryFile(dir=DEFAULT_JAR.parent, suffix=".part", delete=False) as out:
            tmp = Path(out.name)
            with urllib.request.urlopen(TLA_URL) as response:
                shutil.copyfileobj(response, out)
        if (actual := sha256(tmp)) != TLA_SHA256:
            tmp.unlink()
            sys.exit(f"error: tla2tools {TLA_VERSION} checksum mismatch: expected {TLA_SHA256}, got {actual}")
        os.replace(tmp, DEFAULT_JAR)
    actual = sha256(DEFAULT_JAR)
    if actual != TLA_SHA256:
        DEFAULT_JAR.unlink()
        sys.exit(f"error: tla2tools {TLA_VERSION} checksum mismatch: expected {TLA_SHA256}, got {actual}")
    return DEFAULT_JAR


_SECTION = re.compile(
    r"(SPECIFICATION|INIT|NEXT|CONSTANTS?|INVARIANTS?|PROPERT(?:Y|IES)|CONSTRAINTS?|ACTION_CONSTRAINTS?"
    r"|SYMMETRY|VIEW|ALIAS|POSTCONDITION|CHECK_DEADLOCK)\b\s*(.*)"
)


def with_constants(cfg_text: str, overrides: dict[str, str]) -> str:
    """The config with each overridden constant's value replaced, on the CONSTANTS line or after it.

    Fails when an override names a constant the config does not assign, so a typo cannot check the default.
    """
    out, section, applied = [], None, set()
    for line in cfg_text.splitlines():
        stripped = line.strip()
        header = _SECTION.fullmatch(stripped)
        if header:
            section = header.group(1)
        body = header.group(2) if header else stripped
        if section is not None and section.startswith("CONSTANT") and "=" in body:
            name, value = (part.strip() for part in body.split("=", 1))
            if name in overrides:
                value = overrides[name]
                applied.add(name)
            line = f"{section} {name} = {value}" if header else f"    {name} = {value}"
        out.append(line)
    if missing := set(overrides) - applied - {"SPECIFICATION"}:
        raise ValueError(f"overrides name constants the config does not assign: {sorted(missing)}")
    return "\n".join(out) + "\n"


def config(fair_cfg: str, overrides: dict[str, str], invariant: str | None) -> str:
    """The fair config with constants or the specification replaced and one property kept.

    With an invariant, that invariant replaces the config's invariants and temporal properties; without one, the
    config's temporal properties stay and its invariants go. Every other section (constraints, symmetry, view)
    passes through unchanged.
    """
    out, section = [], None
    for line in with_constants(fair_cfg, overrides).splitlines():
        stripped = line.strip()
        if m := _SECTION.fullmatch(stripped):
            section, rest = m.group(1), m.group(2)
            if section == "SPECIFICATION":
                out.append(f"SPECIFICATION {overrides.get('SPECIFICATION', rest)}")
                continue
        dropped = section is not None and (
            section.startswith("INVARIANT") or (invariant is not None and section.startswith("PROPERT"))
        )
        if dropped or (section == "SPECIFICATION" and not m):
            continue
        out.append(line)
    if invariant:
        out += ["INVARIANTS", f"    {invariant}"]
    return "\n".join(out) + "\n"


def tlc(jar: Path, work: Path, spec: Path, cfg_text: str, name: str, dump: Path | None = None,
        workers: str = "1") -> str:
    cfg = work / f"{name}.cfg"
    cfg.write_text(cfg_text)
    command = ["java", "-XX:+UseParallelGC", "-cp", str(jar), "tlc2.TLC", "-workers", workers,
               "-deadlock", "-cleanup", "-metadir", str(work / f"{name}.states"),
               "-config", cfg.name, spec.name]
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


_TOKEN = re.compile(r'\s*(<<|>>|\|->|"(?:[^"\\]|\\.)*"|-?\d+|[\[\]{},]|[A-Za-z_]\w*)')


def parse_value(text: str) -> Any:
    """A TLC value: booleans, strings, integers, sequences and sets (as lists) and records (as dicts)."""
    tokens, end = [], 0
    while match := _TOKEN.match(text, end):
        tokens.append(match.group(1))
        end = match.end()
    if text[end:].strip():
        raise ValueError(f"unsupported TLC value: {text}")
    position = 0

    def value() -> Any:
        nonlocal position
        token = tokens[position]
        position += 1
        if token in {"TRUE", "FALSE"}:
            return token == "TRUE"
        if token.startswith('"'):
            return token[1:-1]
        if token in {"<<", "{"}:
            close = ">>" if token == "<<" else "}"
            items = []
            while tokens[position] != close:
                items.append(value())
                if tokens[position] == ",":
                    position += 1
            position += 1
            return items
        if token == "[":
            record = {}
            while tokens[position] != "]":
                key = tokens[position]
                if tokens[position + 1] != "|->":
                    raise ValueError(f"unsupported TLC value: {text}")
                position += 2
                record[key] = value()
                if tokens[position] == ",":
                    position += 1
            position += 1
            return record
        return int(token)

    parsed = value()
    if position != len(tokens):
        raise ValueError(f"unsupported TLC value: {text}")
    return parsed


def parse_dot(path: Path) -> tuple[dict[str, State], list[tuple[str, str, str]], set[str]]:
    """The states, labeled edges and initial states (TLC fills those) of a `-dump dot,actionlabels` graph."""
    states, edges, initial = {}, [], set()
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
            if line.endswith(",style = filled]"):
                initial.add(m.group(1))
    return states, edges, initial


def field_value(state: State, name: str) -> Any:
    """A variable, or one entry of a record-valued variable as `var.key`."""
    value = state
    for part in name.split("."):
        value = value[part]
    return value


@dataclass
class Export:
    """How a model's TLC graph becomes the replay graph."""

    spec: str
    fields: list[str]
    suspended: Callable[[State], bool]
    parameter: Callable[[str, State, State], Any] = lambda action, before, after: None
    final: Callable[[State], bool] = lambda state: False
    constants: dict[str, Any] = field(default_factory=dict)


def export_graph(states: dict[str, State], edges, initial: set[str], export: Export) -> str:
    """The graph between suspension points; the code's steps in between are deterministic."""
    successors: dict[str, list[tuple[str, str]]] = {key: [] for key in states}
    for source, action, target in edges:
        if source != target:
            successors[source].append((action, target))

    def settle(key: str) -> str:
        while not export.suspended(states[key]):
            following = {target for _, target in successors[key]}
            if len(following) != 1:
                sys.exit(f"error: code step from {states[key]} is not deterministic")
            key = following.pop()
        return key

    roots = [key for key in states if key in initial]
    if not roots:
        sys.exit("error: the TLC graph marks no initial state")
    seen, frontier, kept = set(roots), list(roots), []
    while frontier:
        source = frontier.pop()
        if export.final(states[source]):
            continue
        for action, target in successors[source]:
            parameter = export.parameter(action, states[source], states[target])
            settled = settle(target)
            kept.append((source, action, parameter, settled))
            if settled not in seen:
                seen.add(settled)
                frontier.append(settled)
    variables = sorted(states[roots[0]])
    quiescent = sorted(seen, key=lambda key: [str(states[key][v]) for v in variables])
    index = {key: i for i, key in enumerate(quiescent)}
    initial = sorted(index[key] for key in roots)
    exported = {(index[s], a, p, index[t]) for s, a, p, t in kept}
    lines = ["{",
             f'  "spec": "{export.spec}",',
             f'  "constants": {json.dumps(export.constants, sort_keys=True)},',
             f'  "fields": {json.dumps(export.fields)},',
             f'  "initial": {json.dumps(initial)},',
             '  "states": [']
    def block(rows: list[str]) -> list[str]:
        return [f"    {row}," for row in rows[:-1]] + [f"    {row}" for row in rows[-1:]]

    lines += block([json.dumps([field_value(states[key], f) for f in export.fields]) for key in quiescent])
    lines += ["  ],", '  "edges": [']
    lines += block([json.dumps(list(e)) for e in sorted(exported, key=lambda e: (e[0], e[1], str(e[2]), e[3]))])
    lines += ["  ]", "}"]
    return "\n".join(lines) + "\n"


def run_model(
    description: str,
    spec: Path,
    fair_cfg: Path,
    graph: Path,
    expected_failures: list[tuple[str, dict[str, str], str | None, str]],
    export: Export,
    passing: list[tuple[str, dict[str, str]]] = (),
) -> int:
    """Checks the fair model, each expected failure and each extra passing config, then writes or checks the graph.

    expected_failures: (name, cfg overrides, invariant or None for Terminates, expected outcome).
    passing: (name, cfg overrides) runs of the full fair config that must also pass, such as wider bounds.
    """
    parser = argparse.ArgumentParser(description=description)
    parser.add_argument("--jar", default=os.environ.get("TLA2TOOLS_JAR"))
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--write", action="store_true", help="rewrite the committed graph")
    mode.add_argument("--check", action="store_true", help="fail when the committed graph is stale")
    args = parser.parse_args()
    jar = tla_jar(args.jar)
    fair = fair_cfg.read_text()
    failures = 0
    with tempfile.TemporaryDirectory(prefix=f"{spec.stem}-") as tmp:
        work = Path(tmp)
        shutil.copy(spec, work)
        dot = work / "graph.dot"
        output = tlc(jar, work, spec, fair, "fair", dump=dot)
        result = outcome(output)
        print(f"{'ok' if result == 'pass' else 'FAIL'}: fair model ({result})")
        if result != "pass":
            print(output)
            return 1
        for name, overrides in passing:
            cfg = with_constants(fair, overrides)
            output = tlc(jar, work, spec, cfg, re.sub(r"\W+", "-", name), workers="auto")
            result = outcome(output)
            failures += result != "pass"
            print(f"{'ok' if result == 'pass' else 'FAIL'}: {name} ({result})")
            if result != "pass":
                print(output)
        for name, overrides, invariant, expected in expected_failures:
            output = tlc(jar, work, spec, config(fair, overrides, invariant), re.sub(r"\W+", "-", name))
            result = outcome(output)
            ok = result == expected
            failures += not ok
            print(f"{'ok' if ok else 'FAIL'}: {name} (expected {expected}, got {result})")
            if result == "error":
                print(output)
        text = export_graph(*parse_dot(dot), export)
    if args.write:
        graph.parent.mkdir(parents=True, exist_ok=True)
        graph.write_bytes(gzip.compress(text.encode(), mtime=0))
        print(f"wrote {graph.relative_to(ROOT)}")
    elif args.check and (not graph.is_file() or gzip.decompress(graph.read_bytes()).decode() != text):
        print(f"FAIL: {graph.relative_to(ROOT)} is stale; rerun with --write")
        failures += 1
    return 1 if failures else 0
