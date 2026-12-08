# Newest-edge walk model

`NewestEdgeWalk.tla` models the walk behind Jump to newest, a landing's return
to the newest message and a send's reveal. TLC checks it, and
`NewestEdgeWalkModelCoverageTest` replays every checked transition against
the production code. Read the model's guarantees together with its bounds
and the boundary of what it models. It does not prove that the app is correct.

## Running

```sh
python3 formal/conversation-window/verify_newest_edge_walk.py --check   # what CI runs
python3 formal/conversation-window/verify_newest_edge_walk.py --write   # after changing the spec
```

The runner downloads TLC v1.7.4 to `build/formal/` and checks its SHA-256, the
same pin MDK uses. Set `TLA2TOOLS_JAR` to use a local copy instead. It needs
Java 17 or newer and Python 3.10 or newer. The run takes about 20 seconds.
`--write` regenerates
`app/src/test/resources/formal/NewestEdgeWalk.graph.json.gz`, the state graph
the Kotlin test replays. `--check` fails when the committed graph is stale.

## What is checked

| Property | Meaning |
| --- | --- |
| `NoSilentDrop` | A wanted walk whose own pages answer reaches the newest edge, provided at most `BusyWaits` pages start elsewhere or at most `BusyWaits` returns go unanswered. A page in flight is waited out, not read as a finished page (#4863, #4887). |
| `NoPageAfterTakeover` | Once the reader takes over, the walk admits no page. A page admitted before the takeover still runs. |
| `NoReturnAfterTakeover` | A return that holds the window guard after a takeover leaves the window alone. A return already past that check still completes. |
| `TruthfulResult` | A wanted walk whose returns are answered reports the newest edge only when it ends there. |
| `LatestAtEdge`, `GuardConsistent`, `TypeOK` | The window follows the latest only at the edge; one page at a time; the guard has one holder. |
| `Terminates` | Every walk ends, under weak fairness for the walk and for MDK's answers. |

The runner also checks that each of the following fails as expected:

| Expected failure | What it shows |
| --- | --- |
| `UnfairSpec` violates `Terminates` | The liveness check is not vacuous. |
| `NoSilentDropUnbounded` | The walk can give up. It does so only after more pages interleave, and more returns go unanswered, than `CONVERSATION_TAIL_BUSY_WAITS` covers. |
| `TruthfulResultUnbounded` | The result is read before the final return, so a walk can report the edge and end one page short: the edge moves while that return waits, and the return goes unanswered or the reader takes over. Jump to newest stays on screen, because `hasMoreAfter()` is true again. |
| `Mutant = "noAwait"` violates `NoSilentDrop` | The bug #4887 fixed: a page in flight read as a finished one. |
| `Mutant = "noLoadCheck"` violates `NoPageAfterTakeover` | The first takeover fix in #4887. |
| `Mutant = "noGuardRecheck"` violates `NoReturnAfterTakeover` | The second takeover fix in #4887. |
| `Witness*` invariants | Each interesting state (a busy wait, a takeover during a queued return or a page, an edge reached after a wait) is reachable. Without them the properties could hold vacuously. |
| `NoWaitAfterTakeover` | An open finding, described below. |

### Finding: the walk waits after a takeover

Tracked in #4918.

`walkToNewestEdge` composes `awaitPageInFlight() && stillWanted()`, so a walk
whose reader already took over still waits for a page in flight before it
stops. The KDoc on `loadToNewestEdge` says the walk waits "only while
`stillWanted` holds". The window does not move, so the cost is a delay before
a landing's coroutine ends. `NoWaitAfterTakeover` records the gap until the
code or the KDoc changes.

## Bounds

`NewestEdgeWalk.cfg` fixes the bounds: `BusyWaits = 3` (the production value,
which the test asserts), up to 2 pages from the newest edge, 4 pages started
elsewhere, 1 new message, 4 unanswered returns and 1 walk page that answers
no new rows. TLC explores every interleaving within these bounds, about 6,000
states. A result holds only within them; raise a bound in the config to
check further.

## Correspondence

The walk runs on the main thread, so it runs without interruption between
suspension points. The model gives its internal steps priority. Everything
else, including the answer to a call the walk is suspended on, happens only
while the walk is suspended.

| Model | Production |
| --- | --- |
| `Tap` .. `Final` | `loadConversationTimelineToNewest` in `ui/conversation/ConversationLogic.kt`, composed with `stillWanted` by `walkToNewestEdge` in `ui/conversation/NewestEdgeWalk.kt` |
| `ReturnLock`, `ReturnCheck`, `ReturnOk`, `ReturnFail` | `returnToLatestUnderGuard` in `ui/conversation/NewestEdgeWalk.kt`, which `returnToLatestWindow` in `state/ConversationWindow.kt` calls under `timelineSubscriptionActiveCallMutex`. MDK's `returnToLatest` either reaches the newest edge or does not answer. |
| `Page`, `WalkPageDone` | `loadNewerTimelinePage`: `loadNewerPageInternal` in `state/ConversationTimelinePaging.kt` answers no progress at the edge or while a page is in flight, and pages under the guard |
| `Busy`, `AfterAwait` | `awaitPageInFlight` in `state/ConversationTimelinePaging.kt` |
| `ForeignBegin`, `ForeignDone` | Pages started by prefetch or reader scrolling. A newer page moves towards the edge. An older one moves away and off the latest. |
| `ReturnWake`, `AwaitWake`, `Resume` | A coroutine resumed by the guard or by the page's end is dispatched later, so others may run first |
| `NewMessage`, `Takeover` | A message arriving; the reader dragging or navigating, which ends `ownsNavigation` |

The replay test drives the real `walkToNewestEdge`,
`loadConversationTimelineToNewest` and `returnToLatestUnderGuard` with a real
`Mutex`. Fakes stand in for paging and MDK. The fakes copy the in-flight
check and guard use of `loadNewerPageInternal` and `awaitPageInFlight`, so a
change to those functions needs a matching change to the fakes and the model.

Not modeled: other holders of the window guard, such as parking or anchoring, which can delay an admitted page until after a takeover; the controller's subscription lookup and teardown, the window's
generation and revision cursor, cancellation of the walk's coroutine, the
automatic-paging backoff (`automaticPaging.newer.blocked`), which makes a
reveal's page answer no progress with no page in flight, and
`snapshotFlow` conflating a page that ends and another that starts before
`awaitPageInFlight` resumes.

## Changing the walk

The [formal models guide](../../.agents/skills/formal-models/SKILL.md) covers changing and adding models.

Change the spec first, run `--write`, and commit the spec and graph together
with the code. If the replay test fails after a code change, the code no
longer matches the model: fix the code, or change the model and say why in
the pull request.
