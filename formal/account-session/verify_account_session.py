#!/usr/bin/env python3
"""Model-check AccountSession.tla and export the graph the Kotlin replay test runs.

Checks, all with TLC from the pinned tla2tools jar:

* the fair model satisfies every invariant and Terminates, with two
  selections or one selection and a sign-out;
* the same holds with both selections and the sign-out (not replayed);
* without fairness, Terminates fails (the liveness check is not vacuous);
* each re-injected defect (Mutant) violates its property;
* each reachability witness is reached, so no property holds vacuously.

The fair model's state graph, reduced to the points where every coroutine is
suspended, is written gzipped to the test resources. --check fails when the
committed graph differs, so the spec and the replay test cannot drift apart.
"""

from __future__ import annotations

import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
from tlc_support import ROOT, Export, run_model  # noqa: E402

HERE = Path(__file__).resolve().parent
ACTORS = ["e1", "e2", "so"]
FIELDS = (["scenario", "gen", "active", "signedOut", "leaving", "runtime"]
          + [f"{v}.{x}" for v in ["pc", "target", "myGen", "effects"] for x in ACTORS]
          + ["ghostStalePrepare", "ghostStalePublish", "ghostStaleEffect", "ghostSuccessorOverride"])

# (name, cfg overrides, invariant or None for Terminates, expected outcome)
EXPECTED_FAILURES = [
    ("unfair", {"SPECIFICATION": "UnfairSpec"}, None, "liveness"),
    ("mutant noRestoreCheck", {"Mutant": '"noRestoreCheck"'}, "NoStalePrepare", "NoStalePrepare"),
    # A request waiting for the gate behind another is replaced only by a third, so this needs "both".
    ("mutant noRestoreGenCheck", {"Mutant": '"noRestoreGenCheck"', "Scenarios": '{"both"}'}, "NoStalePrepare",
     "NoStalePrepare"),
    ("mutant noRecheck", {"Mutant": '"noRecheck"'}, "NoStalePublish", "NoStalePublish"),
    ("mutant noEffectFence", {"Mutant": '"noEffectFence"'}, "NoStaleEffect", "NoStaleEffect"),
    ("mutant noPostWorkFence", {"Mutant": '"noPostWorkFence"'}, "NoStaleEffect", "NoStaleEffect"),
    ("mutant noRetire", {"Mutant": '"noRetire"'}, "NoStaleEffect", "NoStaleEffect"),
    ("mutant successorBegin", {"Mutant": '"successorBegin"'}, "SuccessorYields", "SuccessorYields"),
] + [
    (f"witness {w}", {}, w, w)
    for w in ["WitnessSupersededDuringHide", "WitnessSuccessorPublished", "WitnessSuccessorYields",
              "WitnessSignedOutReselected", "WitnessRefreshCut", "WitnessSuccessorRequeued",
              "WitnessRouteStandsDown", "WitnessPostWorkCut"]
]


def parameter(action: str, before: dict, after: dict) -> str | None:
    """Which coroutine an outside event answers, and with what."""
    if action == "ReplaceRuntime":
        return None
    actor = after["ready"][0]
    if action == "Select":
        return f"{actor}:{after['target'][actor]}"
    if action in {"PrepareDone", "SignOutDone"}:
        return f"{actor}:{str(after['prepOk'][actor]).lower()}"
    return actor


EXPORT = Export(
    spec="AccountSession",
    fields=FIELDS,
    suspended=lambda state: state["ready"] == [],
    parameter=parameter,
)

if __name__ == "__main__":
    sys.exit(run_model(
        __doc__.splitlines()[0],
        HERE / "AccountSession.tla",
        HERE / "AccountSession.cfg",
        ROOT / "app/src/test/resources/formal/AccountSession.graph.json.gz",
        EXPECTED_FAILURES,
        EXPORT,
        passing=[("selections and sign-out together", {"Scenarios": '{"both"}'})],
    ))
