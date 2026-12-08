---
name: formal-models
description: Model a concurrent Android state machine in TLA+, check it with TLC and replay the checked state graph against the production code. Use when adding or changing a model under formal/, or when a change touches code a model replays (start with formal/conversation-window). Skip ordinary unit-testable logic.
---

# Formal models

A model is worth adding when a state machine has failed under specific interleavings (coroutines resumed out of
order, a guard handed over, the reader taking over mid-operation) and unit tests cover only the orders someone
wrote down. It is not worth it for logic with one thread of control or for rendering. Keep each model small: the
code it describes should fit in one or two functions with suspension points you can name.
[`formal/conversation-window`](../../../formal/conversation-window/README.md) is the reference; copy its layout.
[`formal/account-session`](../../../formal/account-session/README.md) shows several coroutines sharing a FIFO `Mutex`.
New runners use `formal/tlc_support.py` (TLC pin, config overrides, graph export and `--check`) and new replay tests
use `ModelGraph` in `app/src/test/java/dev/ipf/whitenoise/android/formal/` (prefix, continuation, every-edge replay).

## Changing code a model replays

`--check` (`python3 formal/<model>/verify_*.py --check`) checks the spec and that the committed graph matches it. It
does not read Kotlin. The replay test (`*ModelCoverageTest`) checks the code: if it fails, the code left the model.
Fix the code, or change the spec, run `--write`, and commit the spec, graph and code together, saying in the PR why
the model changed. Never edit the exported graph by hand. Functions the test replaces with fakes carry a KDoc
pointer to the model; change the fake with them. Closing an open finding means moving its property from the runner's
`EXPECTED_FAILURES` into the `.cfg` invariants.

## Adding a model

1. **Extract the seam.** Move the state machine behind a small interface (`NewestEdgePaging`) and a function the
   production caller and the test both call (`walkToNewestEdge`). The move must keep behavior; say which callers you
   traced. Keep model-only names out of production code.
2. **Write the spec.** One action per step between suspension points. Model the main thread: the code's own steps
   take priority, and everything else (answers to calls it awaits, other coroutines, the reader) happens only while
   it is suspended. Stop the environment once the code returns, so later events do not count against its result.
Model a resumed coroutine as dispatched later with a separate `Resume` step. Add ghost variables
   for "this happened after X" properties. Give weak fairness only to steps the code or the native layer guarantees.
3. **Prove the checks can fail.** The runner must show each of these, or a property can hold vacuously:
   the spec without fairness violates the liveness property; each past bug, re-added as a `Mutant`, violates its
   property; each interesting state has a `Witness*` invariant TLC reaches; a bound you rely on has an unbounded
   form that fails. A known open finding stays an expected failure linked to its issue.
4. **Export and replay.** Dump the graph (`-dump dot,actionlabels`), keep only states where the code is suspended,
   assert the steps in between are deterministic, and gzip it with `mtime=0` so `--check` is reproducible. The test
   drives the real code with `StandardTestDispatcher` and `CompletableDeferred` fakes, replays every edge through a
   shortest prefix and continuation, and compares the projected state after each one. Call `runCurrent()` only after
   answering a call the code awaits; outside events must not run it. Queue a foreign lock holder with
   `launch(start = UNDISPATCHED) { mutex.lock() }`: `Mutex.unlock` hands ownership to the waiter before it runs.
   TLC labels each edge with the innermost named operator on the path to it whose body is not a disjunction: it looks
   through `\/`, `\E` and calls to such operators. Give every action its own operator with a conjunction body (an
   environment wrapper whose body is a disjunction keeps the inner names) and list unchanged variables explicitly. With
   several coroutines, attribute each fake call to its caller with `CoroutineName`, and split independent scenarios into
   separate initial states when the joint graph is too large to replay; check the joint configuration in TLC without
   exporting it.
5. **Show the replay can fail.** Break the production code in each place the model constrains and confirm the test
   fails. List those mutations in the PR.
6. **Register it.** Pin TLC by version and SHA-256 (the same `tla2tools.jar` MDK uses), add a job to
   `.github/workflows/formal-models.yml`, register the test in [invariant gates](../../../docs/invariant-gates.md),
   and write the README: how to run, the properties and expected failures, the bounds, a model-to-code table and
   what is not modeled. Point the KDoc of every function the test fakes at the model; a PR that otherwise changes no
   production source may name them in the README and the gate registry instead. Production source changes still
   need manual-guide fragments and the repository's lint rules.

State results as "holds within these bounds", never as proof that the app is correct. Scheduling assumptions are
bounds too: say where the test dispatcher's order differs from production (`Dispatchers.Main.immediate` can run a
resumed waiter inline) and why it does not matter, and model every suspension the callers add (a `beforePrepare`
hook, a post-activation wait), not only the ones inside the function under test.
