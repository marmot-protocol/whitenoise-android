# Account session model

`AccountSession.tla` models how `AppAccountSessionCoordinator` orders account
selections, signing out of the active account and the automatic switch to the
remaining account after it. TLC checks it, and
`AccountSessionModelCoverageTest` replays every exported transition against
the production coordinator. The joint run with both selections and sign-out is
checked by TLC but exports no graph (see the bounds below). Read the model's
guarantees together with its bounds and the boundary of what it models. It
does not prove that the app is correct.

## Running

```sh
python3 formal/account-session/verify_account_session.py --check   # what CI runs
python3 formal/account-session/verify_account_session.py --write   # after changing the spec
```

The runner uses the shared `formal/tlc_support.py`, and new runners should use
it too. `verify_newest_edge_walk.py` still has its own TLC pin and download
code, so a change to the shared pin does not reach it. The helper downloads
TLC v1.7.4 to `build/formal/` and checks its SHA-256, or uses `TLA2TOOLS_JAR`.
It needs Java 17 or newer and Python 3.10 or newer. The run takes about two
minutes. `--write` regenerates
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

The safety properties are about starting work: no stale preparation,
publication or refresh begins. Work that began while its request was current
may finish after a newer request replaced it. A native preparation or a
refresh already under way completes, and the next fence stops what would
follow it.

The runner also checks that each of the following fails as expected:

| Expected failure | What it shows |
| --- | --- |
| `UnfairSpec` violates `Terminates` | The liveness check is not vacuous. |
| `Mutant = "noRestoreCheck"` violates `NoStalePrepare` | Restoring without rechecking the owner of a request that waited for the gate. |
| `Mutant = "noRestoreGenCheck"` violates `NoStalePrepare` with `Scenarios = {"both"}` | Restoring a request that a newer one replaced while it waited for the gate. Only a third request can do that, so the default scenarios do not reach it. |
| `Mutant = "noRecheck"` violates `NoStalePublish` | Publishing without rechecking after hiding the previous account's shortcuts. |
| `Mutant = "noEffectFence"` violates `NoStaleEffect` | Running a refresh without rechecking after the previous one. |
| `Mutant = "noPostWorkFence"` violates `NoStaleEffect` | Running the first refresh without rechecking after the caller's post-activation work. |
| `Mutant = "noRetire"` violates `NoStaleEffect` | Signing out without retiring the selections in flight. |
| `Mutant = "successorBegin"` violates `SuccessorYields` | Starting the successor unconditionally instead of only while the sign-out is still the newest request. |
| `Witness*` invariants | Each interesting state is reachable: a request replaced while it hides shortcuts, the successor published, the successor yielding to a newer selection, the signed-out account selected again, a refresh chain cut short, a selection taking the gate between sign-out and successor, a request standing down after routing because a newer one replaced it, and a request replaced during the caller's post-activation work. Without them the properties could hold vacuously. |

## Bounds

Two accounts, one runtime replacement, and two of the three requests at a
time: two explicit selections, or one selection and a sign-out with its
successor. Each preparation and native sign-out may fail. TLC explores every
interleaving of these, about 13,000 states, and the exported graph of points
where every coroutine is suspended has about 5,400 states and 8,100
transitions. The runner also checks all three requests together (about
450,000 states) without exporting that graph, which is too large to replay
in unit tests. Only three requests can replace one that waits for the gate,
so the replay covers the owner half of the restore check and
`AppAccountSessionCoordinatorTest.delayedRoutingCannotOvertakeNewerActivationOrNativePrepare`
covers its generation half.

Outside events (a tap, a native answer, a runtime replacement) happen only
when every coroutine is suspended: a coroutine woken by an answer or by the
gate runs to its next suspension first. That is a bound of the model and the
replay, not a property of the production dispatcher, where a posted
resumption and an input event can arrive in either order. Interleavings in
which an outside event lands between a wake-up and the coroutine running are
not explored.

## Correspondence

Every coordinator step runs on the main thread, so it runs without
interruption between suspension points. The lifetime gate is a FIFO `Mutex`:
unlock hands ownership to the first waiter. The model and the replay's
`StandardTestDispatcher` let the releasing coroutine continue first and run
the waiter later. Production callers use `Dispatchers.Main.immediate`, which
can run the waiter inside `unlock`, before the releaser continues. The two
orders agree here. Most releasers suspend or return right after unlocking.
The exception is a request that refreshes at once after publishing: the
successor, and a selection whose caller passes no post-activation work. If
the waiter runs first, it either retires the releaser (a sign-out queued
behind a selection), so the refresh is not admitted, or changes nothing the
admission reads: a waiting selection suspends before it changes anything,
or it is newer than the releaser, which already fails the admission. If the
releaser runs first, it admits the refresh while it is still current, the
same state as a sign-out that starts after the refresh began, which the
model explores. The model gives every explicit selection a post-activation
wait and the successor none.

| Model | Production |
| --- | --- |
| `Start` | `activate` in `state/AppAccountSessionCoordinator.kt`: `beginRequest`, then `beforePrepare` |
| `Routed` | The callers' `beforePrepare` (`routePendingAccountSetup` in `WhiteNoiseAppState`) with no account setup pending: it reads native setup state, then stands down if a newer request replaced this one |
| `Restore`, `Prepared` | `restoreIfCurrent` under `withLifetime`, and `AppAccountSessionActivation.prepare` |
| `Projected` | `loadLocalProjection` outside the gate, then the `stillWanted` check in `commitCurrentRequest` |
| `Admit`, `Hidden`, `Publish` | `publishIfCurrent`: `allowed()`, `hidePreviousAccountShortcuts`, `allowed()` again, `publish`; then an explicit selection runs `awaitPostActivationWork` (`PostWork`) |
| `Refreshed` | `refreshActivatedAccount`: four adapters, each behind `isCurrent()` |
| `SoStart`, `SoLock`, `SoNative` | `WhiteNoiseAppState.signOutActiveAccount`: owner check under the gate, `retireSelectionsForSignOut`, native sign-out |
| `SuccLock` | `activateAfterSignOutIfCurrent`: `beginRequestIfCurrent` under the gate, `beforePrepare` outside it, then the same commit as `activate` with `ownerIsCurrent` added to `shouldActivate`; `refreshAfterSignOut` refreshes at once, with no post-activation wait |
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
coroutine; pending account setup in `routePendingAccountSetup`, including the
empty pass through the gate a replaced route makes (it changes nothing the
model observes); `routeIfPending` cancelling when the runtime is replaced
(the model continues instead, which allows more behavior).

## Changing the coordinator

The [formal models guide](../../.agents/skills/formal-models/SKILL.md) covers changing and adding models.

Change the spec first, run `--write`, and commit the spec and graph together
with the code. If the replay test fails after a code change, the code no
longer matches the model: fix the code, or change the model and say why in
the pull request.
