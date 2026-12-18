---------------------------- MODULE NewestEdgeWalk ----------------------------
(***************************************************************************)
(* The walk behind Jump to newest, a landing's return to the newest message *)
(* and a send's reveal: walkToNewestEdge composing                         *)
(* loadConversationTimelineToNewest with stillWanted, and                  *)
(* returnToLatestUnderGuard. See README.md for the correspondence table.   *)
(*                                                                         *)
(* The walk runs on the main thread, so it moves without interruption      *)
(* between suspension points. The model gives the walk's internal steps    *)
(* priority: every other action (the environment, and the completion of an *)
(* operation the walk is suspended on) is enabled only while the walk is   *)
(* idle, suspended or done.                                                *)
(***************************************************************************)
EXTENDS Naturals

CONSTANTS
    BusyWaits,       \* CONVERSATION_TAIL_BUSY_WAITS
    MaxDistance,     \* newer pages a window can be away from the newest edge
    MaxForeign,      \* pages started by others (prefetch, reader paging)
    MaxNew,          \* new messages arriving during one walk
    MaxReturnFails,  \* returns MDK does not answer (not ready, timeout)
    MaxPageFails,    \* walk pages that fail or answer no new rows
    Mutant           \* "none" or a re-injected historical defect

VARIABLES
    pc,          \* walk position; see Suspended
    distance,    \* newer pages to the newest edge; hasMoreAfter == distance > 0
    latest,      \* the window follows the latest (anchor LATEST)
    page,        \* page in flight: "none" | "walk" | "foreign" (pageLoadInFlight)
    guard,       \* window guard holder: "free" | "walkReturn" | "walkPage" | "foreign"
    waiter,      \* the one coroutine queued on the guard, or "none"
    wanted,      \* stillWanted(): FALSE once the reader took over
    busy,        \* busyWaits counter of the walk
    returned,    \* the walk's `returned` local
    reached,     \* the walk's reachedNewest, fixed when the loop ends
    result,      \* the walk's return value once pc = "Done"
    foreign,     \* foreign pages started so far
    news,        \* new messages so far
    returnFails, \* returns that did not answer so far
    pageFails,   \* walk pages that did not advance so far
    retPc,       \* where a guarded return continues: "first" | "loop" | "final"
    ghostPageAfterTakeover,
    ghostReturnAfterTakeover,
    ghostWaitAfterTakeover

vars == <<pc, distance, latest, page, guard, waiter, wanted, busy, returned,
          reached, result, foreign, news, returnFails, pageFails, retPc,
          ghostPageAfterTakeover, ghostReturnAfterTakeover,
          ghostWaitAfterTakeover>>

Pcs == {"Idle", "Return", "ReturnWait", "ReturnWake", "ReturnCheck", "ReturnFfi",
        "AfterReturn", "Loop", "Page", "PageWait", "PageFfi", "Busy",
        "AwaitWait", "AwaitWake", "AfterAwait", "Final", "Done"}

\* Positions where the walk is suspended (or not running) and others move.
Suspended == pc \in {"Idle", "ReturnWait", "ReturnWake", "ReturnFfi", "PageWait",
                     "PageFfi", "AwaitWait", "AwaitWake", "Done"}

Init ==
    /\ pc = "Idle"
    /\ distance \in 1..MaxDistance
    /\ latest = FALSE
    /\ page = "none"
    /\ guard = "free"
    /\ waiter = "none"
    /\ wanted = TRUE
    /\ busy = 0
    /\ returned = FALSE
    /\ reached = FALSE
    /\ result = FALSE
    /\ foreign = 0
    /\ news = 0
    /\ returnFails = 0
    /\ pageFails = 0
    /\ retPc = "first"
    /\ ghostPageAfterTakeover = FALSE
    /\ ghostReturnAfterTakeover = FALSE
    /\ ghostWaitAfterTakeover = FALSE

Ghosts == <<ghostPageAfterTakeover, ghostReturnAfterTakeover, ghostWaitAfterTakeover>>
Budget == <<foreign, news, returnFails, pageFails>>

-----------------------------------------------------------------------------
(* Walk steps between suspension points.                                    *)

\* The tap: returnToLatest() first.
Tap ==
    /\ pc = "Idle"
    /\ pc' = "Return" /\ retPc' = "first"
    /\ UNCHANGED <<distance, latest, page, guard, waiter, wanted, busy, returned,
                   reached, result, Budget, Ghosts>>

\* returnToLatestUnderGuard: lock the guard, or queue on it.
ReturnLock ==
    /\ pc = "Return"
    /\ IF guard = "free"
          THEN /\ guard' = "walkReturn" /\ waiter' = waiter /\ pc' = "ReturnCheck"
          ELSE /\ guard' = guard /\ waiter' = "walkReturn" /\ pc' = "ReturnWait"
    /\ UNCHANGED <<distance, latest, page, wanted, busy, returned, reached,
                   result, Budget, retPc, Ghosts>>

\* Holding the guard: stillWanted() is checked before MDK is asked; an
\* unwanted return releases the guard without moving the window.
ReturnCheck ==
    /\ pc = "ReturnCheck" /\ guard = "walkReturn"
    /\ IF wanted \/ Mutant = "noGuardRecheck"
          THEN /\ pc' = "ReturnFfi"
               /\ ghostReturnAfterTakeover' = (ghostReturnAfterTakeover \/ ~wanted)
               /\ UNCHANGED <<guard, waiter>>
          ELSE /\ pc' = "AfterReturn"
               /\ guard' = IF waiter = "none" THEN "free" ELSE waiter
               /\ waiter' = "none"
               /\ UNCHANGED ghostReturnAfterTakeover
    /\ UNCHANGED <<distance, latest, page, wanted, busy, returned, reached,
                   result, Budget, retPc, ghostPageAfterTakeover,
                   ghostWaitAfterTakeover>>

\* After the return: `returnToLatest() && !hasMoreAfter()`.
AfterReturn ==
    /\ pc = "AfterReturn"
    /\ CASE retPc = "first" ->
              IF distance = 0
                 THEN /\ pc' = "Done" /\ result' = TRUE /\ reached' = TRUE
                      /\ UNCHANGED <<returned>>
                 ELSE /\ pc' = "Loop" /\ UNCHANGED <<result, reached, returned>>
         [] retPc = "loop" ->
              /\ returned' = (distance = 0)
              /\ pc' = "Loop" /\ UNCHANGED <<result, reached>>
         [] retPc = "final" ->
              /\ pc' = "Done" /\ result' = reached /\ UNCHANGED <<returned, reached>>
    /\ UNCHANGED <<distance, latest, page, guard, waiter, wanted, busy, Budget,
                   retPc, Ghosts>>

\* `while (!returned && hasMoreAfter())`
Loop ==
    /\ pc = "Loop"
    /\ IF ~returned /\ distance > 0
          THEN pc' = "Page"
          ELSE pc' = "Final"
    /\ UNCHANGED <<distance, latest, page, guard, waiter, wanted, busy, returned,
                   reached, result, Budget, retPc, Ghosts>>

\* loadNewer = stillWanted() && loadNewerTimelinePage(): an unwanted walk,
\* the newest edge or a page already in flight answer false without paging.
Page ==
    /\ pc = "Page"
    /\ LET pages == (wanted \/ Mutant = "noLoadCheck") /\ distance > 0 /\ page = "none"
       IN IF pages
          THEN /\ page' = "walk"
               /\ ghostPageAfterTakeover' = (ghostPageAfterTakeover \/ ~wanted)
               /\ IF guard = "free"
                     THEN /\ guard' = "walkPage" /\ waiter' = waiter /\ pc' = "PageFfi"
                     ELSE /\ guard' = guard /\ waiter' = "walkPage" /\ pc' = "PageWait"
          ELSE /\ pc' = "Busy"
               /\ UNCHANGED <<page, guard, waiter, ghostPageAfterTakeover>>
    /\ UNCHANGED <<distance, latest, wanted, busy, returned, reached, result,
                   Budget, retPc, ghostReturnAfterTakeover, ghostWaitAfterTakeover>>

\* `if (busyWaits++ == BUSY || !awaitPageInFlight()) break`, where the walk
\* reads stillWanted() before it waits (#4918).
Busy ==
    /\ pc = "Busy"
    /\ busy' = busy + 1
    /\ IF busy = BusyWaits
          THEN pc' = "Final" /\ UNCHANGED ghostWaitAfterTakeover
          ELSE IF page = "none" \/ Mutant = "noAwait"
                  \/ (~wanted /\ Mutant # "waitAfterTakeover")
                  THEN pc' = "Final" /\ UNCHANGED ghostWaitAfterTakeover
                  ELSE /\ pc' = "AwaitWait"
                       /\ ghostWaitAfterTakeover' = (ghostWaitAfterTakeover \/ ~wanted)
    /\ UNCHANGED <<distance, latest, page, guard, waiter, wanted, returned,
                   reached, result, Budget, retPc, ghostPageAfterTakeover,
                   ghostReturnAfterTakeover>>

\* awaitPageInFlight() && stillWanted(), then `returned = returnToLatest() && ...`
AfterAwait ==
    /\ pc = "AfterAwait"
    /\ IF wanted
          THEN pc' = "Return" /\ retPc' = "loop"
          ELSE pc' = "Final" /\ retPc' = retPc
    /\ UNCHANGED <<distance, latest, page, guard, waiter, wanted, busy, returned,
                   reached, result, Budget, Ghosts>>

\* `val reachedNewest = !hasMoreAfter(); if (reachedNewest && !returned) returnToLatest()`
Final ==
    /\ pc = "Final"
    /\ reached' = (distance = 0)
    /\ IF distance = 0 /\ ~returned
          THEN pc' = "Return" /\ retPc' = "final" /\ result' = result
          ELSE pc' = "Done" /\ retPc' = retPc /\ result' = (distance = 0)
    /\ UNCHANGED <<distance, latest, page, guard, waiter, wanted, busy, returned,
                   Budget, Ghosts>>

WalkStep == Tap \/ ReturnLock \/ ReturnCheck \/ AfterReturn \/ Loop \/ Page
            \/ Busy \/ AfterAwait \/ Final

-----------------------------------------------------------------------------
(* Completions of what the walk is suspended on, and the environment.       *)

\* MDK answers the walk's return: the window holds the newest edge.
ReturnOk ==
    /\ pc = "ReturnFfi" /\ guard = "walkReturn"
    /\ distance' = 0 /\ latest' = TRUE
    /\ guard' = IF waiter = "none" THEN "free" ELSE waiter
    /\ waiter' = "none"
    /\ pc' = "AfterReturn"
    /\ UNCHANGED <<page, wanted, busy, returned, reached, result, Budget, retPc,
                   Ghosts>>

\* MDK does not answer the return (not ready, superseded or timed out).
ReturnFail ==
    /\ pc = "ReturnFfi" /\ guard = "walkReturn"
    /\ returnFails < MaxReturnFails
    /\ returnFails' = returnFails + 1
    /\ guard' = IF waiter = "none" THEN "free" ELSE waiter
    /\ waiter' = "none"
    /\ pc' = "AfterReturn"
    /\ UNCHANGED <<distance, latest, page, wanted, busy, returned, reached,
                   result, foreign, news, pageFails, retPc, Ghosts>>

\* The walk's own newer page answers: it advances, or answers nothing new.
WalkPageDone(advanced) ==
    /\ pc = "PageFfi" /\ guard = "walkPage"
    /\ IF advanced
          THEN /\ distance' = distance - 1 /\ pageFails' = pageFails
               /\ pc' = "Loop"
          ELSE /\ pageFails < MaxPageFails /\ pageFails' = pageFails + 1
               /\ distance' = distance /\ pc' = "Busy"
    /\ page' = "none"
    /\ guard' = IF waiter = "none" THEN "free" ELSE waiter
    /\ waiter' = "none"
    /\ UNCHANGED <<latest, wanted, busy, returned, reached, result, foreign, news,
                   returnFails, retPc, Ghosts>>

\* Someone else begins a page: it marks the page in flight, then takes or
\* queues on the guard. Pages are serialized by the in-flight check.
ForeignBegin ==
    /\ Suspended /\ pc # "Done"
    /\ page = "none" /\ foreign < MaxForeign
    /\ waiter = "none"
    /\ foreign' = foreign + 1
    /\ page' = "foreign"
    /\ IF guard = "free" THEN guard' = "foreign" /\ waiter' = "none"
                         ELSE guard' = guard /\ waiter' = "foreign"
    /\ UNCHANGED <<pc, distance, latest, wanted, busy, returned, reached, result,
                   news, returnFails, pageFails, retPc, Ghosts>>

\* The foreign page lands: a newer page moves towards the edge; an older page
\* moves the window away from it and off the latest. Like the rest of the
\* environment it stops when the walk ends: later landings are not the walk's.
ForeignDone ==
    /\ Suspended /\ pc # "Done"
    /\ page = "foreign" /\ guard = "foreign"
    /\ \E d \in {distance, IF distance > 0 THEN distance - 1 ELSE 0, MaxDistance}:
          /\ distance' = d
          /\ latest' = (latest /\ d = 0)
    /\ page' = "none"
    /\ guard' = IF waiter = "none" THEN "free" ELSE waiter
    /\ waiter' = "none"
    /\ pc' = CASE waiter = "walkReturn" -> "ReturnWake"
               [] waiter = "walkPage" -> "PageFfi"
               [] pc = "AwaitWait" -> "AwaitWake"
               [] OTHER -> pc
    /\ UNCHANGED <<wanted, busy, returned, reached, result, Budget, retPc, Ghosts>>

\* A coroutine woken by the guard hand-off or by the page in flight ending is
\* dispatched later: others may run first. It then holds the guard
\* (ReturnCheck) or reads stillWanted() (AfterAwait).
Resume ==
    /\ pc \in {"ReturnWake", "AwaitWake"}
    /\ pc' = IF pc = "ReturnWake" THEN "ReturnCheck" ELSE "AfterAwait"
    /\ UNCHANGED <<distance, latest, page, guard, waiter, wanted, busy, returned,
                   reached, result, Budget, retPc, Ghosts>>

\* A new message: it joins a window that follows the latest, and otherwise
\* puts the newest edge one page further away.
NewMessage ==
    /\ Suspended /\ pc # "Idle" /\ pc # "Done"
    /\ news < MaxNew
    /\ news' = news + 1
    /\ distance' = IF latest THEN 0 ELSE IF distance < MaxDistance THEN distance + 1 ELSE distance
    /\ UNCHANGED <<pc, latest, page, guard, waiter, wanted, busy, returned,
                   reached, result, foreign, returnFails, pageFails, retPc, Ghosts>>

\* The reader drags or navigates elsewhere: the walk is no longer wanted.
Takeover ==
    /\ Suspended /\ pc # "Idle" /\ pc # "Done"
    /\ wanted
    /\ wanted' = FALSE
    /\ UNCHANGED <<pc, distance, latest, page, guard, waiter, busy, returned,
                   reached, result, Budget, retPc, Ghosts>>

Environment == ReturnOk \/ ReturnFail \/ WalkPageDone(TRUE) \/ WalkPageDone(FALSE)
               \/ ForeignBegin \/ ForeignDone \/ Resume \/ NewMessage \/ Takeover

Next == WalkStep \/ Environment \/ (pc = "Done" /\ UNCHANGED vars)

Fairness ==
    /\ WF_vars(WalkStep)
    /\ WF_vars(ReturnOk \/ ReturnFail)
    /\ WF_vars(WalkPageDone(TRUE) \/ WalkPageDone(FALSE))
    /\ WF_vars(ForeignDone)
    /\ WF_vars(Resume)

Spec == Init /\ [][Next]_vars /\ Fairness

\* Without fairness a walk may stall at a suspension point: Terminates must fail.
UnfairSpec == Init /\ [][Next]_vars

-----------------------------------------------------------------------------
(* Properties.                                                              *)

TypeOK ==
    /\ pc \in Pcs
    /\ distance \in 0..MaxDistance
    /\ latest \in BOOLEAN
    /\ page \in {"none", "walk", "foreign"}
    /\ guard \in {"free", "walkReturn", "walkPage", "foreign"}
    /\ waiter \in {"none", "walkReturn", "walkPage", "foreign"}
    /\ busy \in 0..(BusyWaits + 1)
    /\ retPc \in {"first", "loop", "final"}

\* The window follows the latest only at the newest edge.
LatestAtEdge == latest => distance = 0

\* One page at a time, and the guard is held only by its page or the return.
GuardConsistent ==
    /\ guard = "walkPage" => page = "walk"
    /\ waiter # "none" => guard # "free"
    /\ waiter # guard

\* Follow-up 1 of #4887: a walk whose reader took over admits no page. A
\* page admitted before the takeover still runs once it holds the guard.
NoPageAfterTakeover == ~ghostPageAfterTakeover

\* Follow-up 2 of #4887: a return queued on the guard during a takeover
\* leaves the window where the reader is.
NoReturnAfterTakeover == ~ghostReturnAfterTakeover

\* The #4887 contract: a page in flight is waited out, not read as a
\* finished page, so a wanted walk whose own pages answer reaches the newest
\* edge. The walk gives up only after CONVERSATION_TAIL_BUSY_WAITS waits, and
\* each wait ends in a return that would reach the edge, so a drop takes more
\* interleaved pages and more unanswered returns than BusyWaits. The
\* unbounded form is expected to fail; the runner checks that it does.
NoSilentDropUnbounded == (pc = "Done" /\ wanted /\ pageFails = 0) => result
NoSilentDrop ==
    (foreign <= BusyWaits \/ returnFails <= BusyWaits) => NoSilentDropUnbounded

\* A walk that reports the newest edge ends there. The result is read before
\* the final return, so the edge can move while that return waits: a new
\* message or an older page lands and the return goes unanswered, or the
\* reader takes over. The unbounded form is expected to fail; Jump to newest
\* stays on screen in that case, because hasMoreAfter() is true again.
TruthfulResultUnbounded == (pc = "Done" /\ result) => distance = 0
TruthfulResult == (wanted /\ returnFails = 0) => TruthfulResultUnbounded

\* #4918: a walk whose reader took over does not wait for a page in flight.
NoWaitAfterTakeover == ~ghostWaitAfterTakeover

\* Every walk ends.
Terminates == <>(pc = "Done")

\* Reachability witnesses: each must be violated (found) by TLC.
WitnessBusyWait == ~(pc = "AwaitWait" /\ wanted)
WitnessQueuedTakeover == ~(pc = "ReturnWait" /\ ~wanted)
WitnessPageTakeover == ~(pc = "PageFfi" /\ ~wanted)
WitnessReachedAfterWait == ~(pc = "Done" /\ result /\ busy > 0)
=============================================================================
