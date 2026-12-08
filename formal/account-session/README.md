# Account session model

`AccountSession.tla` models how `AppAccountSessionCoordinator` orders account
selections, signing out of the active account and the automatic switch to the
remaining account after it. TLC checks it, and
`AccountSessionModelCoverageTest` replays every checked transition against
the production coordinator. Read the model's guarantees together with its
bounds and the boundary of what it models. It does not prove that the app is
correct.

## Running

```sh
python3 formal/account-session/verify_account_session.py --check   # what CI runs
python3 formal/account-session/verify_account_session.py --write   # after changing the spec
```

The runner shares `formal/tlc_support.py` with the other models: it downloads
TLC v1.7.4 to `build/formal/` and checks its SHA-256, or uses
`TLA2TOOLS_JAR`. It needs Java 17 or newer and Python 3.10 or newer. The run
takes about two minutes. `--write` regenerates
`app/src/test/resources/formal/AccountSession.graph.json.gz`, the state graph
the Kotlin test replays. `--check` fails when the committed graph is stale.

## What is checked

| Property | Meaning |
| --- | --- |
| `NoStalePrepare` | No account's sign-in is restored for a selection that a newer request replaced, or for a successor whose runtime was replaced. |
| `NoStalePublish` | Only the newest request publishes, and never an account that is signed out, being signed out, or prepared on a replaced runtime. |
| `NoStaleEffect` | None of the four refreshes after activation (profile, privacy, notification settings, delivery) runs for an account that is no longer shown, is being signed out, or belongs to a replaced request or runtime. |
| `SuccessorYields` | The automatic successor never publishes after the user picked an account during the sign-out. |
| `NewestSelectionWins` | Once everything settles, the newest selection is shown if its preparation succeeded and it can still be published. |
| `LockConsistent`, `TypeOK` | The lifetime gate has one owner and a queue of distinct waiters. |
| `Terminates` | Every request ends, under weak fairness for the coordinator and for native answers. |

The runner also checks that each of the following fails as expected:

| Expected failure | What it shows |
| --- | --- |
| `UnfairSpec` violates `Terminates` | The liveness check is not vacuous. |
| `Mutant = "noRestoreCheck"` violates `NoStalePrepare` | Restoring without rechecking a request that waited for the gate. It needs a selection replaced while it queues behind a sign-out, so it runs with all three requests. |
| `Mutant = "noRecheck"` violates `NoStalePublish` | Publishing without rechecking after hiding the previous account's shortcuts. |
| `Mutant = "noEffectFence"` violates `NoStaleEffect` | Running a refresh without rechecking after the previous one. |
| `Mutant = "noRetire"` violates `NoStaleEffect` | Signing out without retiring the selections in flight. |
| `Mutant = "successorBegin"` violates `SuccessorYields` | Starting the successor unconditionally instead of only while the sign-out is still the newest request. |
| `Witness*` invariants | Each interesting state is reachable: a request replaced while it hides shortcuts, the successor published, the successor yielding to a newer selection, the signed-out account selected again, a refresh chain cut short, and a selection taking the gate between sign-out and successor. Without them the properties could hold vacuously. |

## Bounds

Two accounts, one runtime replacement, and two of the three requests at a
time: two explicit selections, or one selection and a sign-out with its
successor. Each preparation and native sign-out may fail. TLC explores every
interleaving of these, about 9,000 states, and the exported graph of points
where every coroutine is suspended has about 3,800 states and 5,500
transitions. The runner also checks all three requests together (about
250,000 states) without exporting that graph, which is too large to replay
in unit tests.

## Correspondence

Every coordinator step runs on the caller's main-thread dispatcher, so it runs
without interruption between suspension points. The lifetime gate is a FIFO
`Mutex`: unlock hands ownership to the first waiter and dispatches it while
the releasing coroutine keeps running. A coroutine woken by a native answer
or a handoff runs before any outside event.

| Model | Production |
| --- | --- |
| `Start` | `activate` in `state/AppAccountSessionCoordinator.kt`: `beginRequest`, then `beforePrepare` |
| `Restore`, `Prepared` | `restoreIfCurrent` under `withLifetime`, and `AppAccountSessionActivation.prepare` |
| `Projected` | `loadLocalProjection` outside the gate, then the `stillWanted` check in `commitCurrentRequest` |
| `Admit`, `Hidden`, `Publish` | `publishIfCurrent`: `allowed()`, `hidePreviousAccountShortcuts`, `allowed()` again, `publish` |
| `Refreshed` | `refreshActivatedAccount`: four adapters, each behind `isCurrent()` |
| `SoStart`, `SoLock`, `SoNative` | `WhiteNoiseAppState.signOutActiveAccount`: owner check under the gate, `retireSelectionsForSignOut`, native sign-out |
| `SuccLock` | `activateAfterSignOutIfCurrent`: `beginRequestIfCurrent` under the gate, then the same commit as `activate` with `ownerIsCurrent` added to `shouldActivate`; `refreshAfterSignOut` |
| `Select`, `SignOut`, `PrepareDone`, `Answer`, `SignOutDone`, `ReplaceRuntime` | The user and the native layer |

The replay test drives the real coordinator. A fake
`AppAccountSessionActivation` answers native calls with deferreds and copies
`canPublish` (signed-out accounts and replaced runtimes are rejected). The
sign-out caller in the test copies the order `signOutActiveAccount` follows
around the coordinator, so a change to that order needs a matching change to
the test and the model.

Not modeled: the push-token locks and other work in `signOutActiveAccount`
before the owner recheck; wiping an account and runtime teardown
(`prepareForAccountTeardown`); `publishCreatedIdentity`,
`publishSignedOutIdentity` and imported identities; startup restoration
(`isInForeground`); a suspending `cancelOutgoingDeviceLink`; the handoff's
requested-account bookkeeping and snapshot slot; cancellation of a caller's
coroutine.

The replay covers the restore recheck only in states with two requests, where
the check cannot fail. `AppAccountSessionCoordinatorTest.delayedRoutingCannotOvertakeNewerActivationOrNativePrepare`
covers it directly, and the three-request TLC run covers it in the model.

## Changing the coordinator

The [formal models guide](../../.agents/skills/formal-models/SKILL.md) covers changing and adding models.

Change the spec first, run `--write`, and commit the spec and graph together
with the code. If the replay test fails after a code change, the code no
longer matches the model: fix the code, or change the model and say why in
the pull request.
