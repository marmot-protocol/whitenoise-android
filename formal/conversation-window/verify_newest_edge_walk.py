#!/usr/bin/env python3
"""Model-check NewestEdgeWalk.tla and export the graph the Kotlin replay test runs.

Checks, all with TLC from the pinned tla2tools jar:

* the fair model satisfies every invariant and Terminates;
* without fairness, Terminates fails (the liveness check is not vacuous);
* the unbounded no-drop contract fails, documenting the busy-wait bound;
* each re-injected historical defect (Mutant) violates its property;
* each reachability witness is reached, so no property holds vacuously;

The fair model's state graph, reduced to the points where the walk is
suspended, is written gzipped to the test resources. Once the walk is done
nothing it owns can change, so transitions out of Done are left out. --check
fails when the committed graph differs, so the spec and the replay test
cannot drift apart.
"""

from __future__ import annotations

import re
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
from tlc_support import ROOT, Export, run_model  # noqa: E402

HERE = Path(__file__).resolve().parent
FAIR_CFG = HERE / "NewestEdgeWalk.cfg"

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
    ("mutant waitAfterTakeover (before #4918)", {"Mutant": '"waitAfterTakeover"'}, "NoWaitAfterTakeover",
     "NoWaitAfterTakeover"),
] + [
    (f"witness {w}", {}, w, w)
    for w in ["WitnessBusyWait", "WitnessQueuedTakeover", "WitnessPageTakeover",
              "WitnessReachedAfterWait"]
]


def parameter(action: str, before: dict, after: dict):
    """What an outside event answers: the edge's new distance, or whether the walk's page succeeded."""
    if action == "ForeignDone":
        return after["distance"]
    if action == "WalkPageDone":
        return after["pageFails"] == before["pageFails"]
    return None


EXPORT = Export(
    spec="NewestEdgeWalk",
    fields=EXPORTED,
    suspended=lambda state: state["pc"] in SUSPENDED,
    parameter=parameter,
    # Once the walk is done nothing it owns can change.
    final=lambda state: state["pc"] == "Done",
    constants={m.group(1): int(m.group(2))
               for m in re.finditer(r"^\s+(\w+) = (\d+)$", FAIR_CFG.read_text(), re.MULTILINE)},
)


if __name__ == "__main__":
    sys.exit(run_model(
        __doc__.splitlines()[0],
        HERE / "NewestEdgeWalk.tla",
        FAIR_CFG,
        ROOT / "app/src/test/resources/formal/NewestEdgeWalk.graph.json.gz",
        EXPECTED_FAILURES,
        EXPORT,
    ))
