---------------------------- MODULE AccountSession ----------------------------
(***************************************************************************)
(* Account selection, sign-out and the automatic successor, as ordered by  *)
(* AppAccountSessionCoordinator (state/AppAccountSessionCoordinator.kt).   *)
(*                                                                         *)
(* Two explicit selections ("e1", "e2") race one sign-out ("so") of the    *)
(* active account, which then activates the other account unless a newer   *)
(* selection won. Every step of these coroutines runs on the main thread,  *)
(* so the code between two suspension points is one action. The lifetime  *)
(* Mutex is FIFO and hands ownership to its first waiter on unlock; a      *)
(* coroutine woken by a completion or a handoff waits in `ready` and runs  *)
(* before anything outside the coordinator happens. The environment        *)
(* answers native and caller calls (the setup read in beforePrepare,     *)
(* prepare, the local projection read, shortcut hiding, the caller's       *)
(* post-activation work, the four refreshes, native sign-out) and may      *)
(* replace the runtime once.                                               *)
(*                                                                         *)
(* `gen` is the handoff's request generation: every selection and the      *)
(* sign-out's retirement advance it, and the successor advances it only     *)
(* if the retirement is still the newest request.                          *)
(***************************************************************************)
EXTENDS Naturals, Sequences, FiniteSets

CONSTANTS
    Mutant,     \* "none" or a re-injected defect, see the runner
    Scenarios   \* which coroutines may start: "selections" (e1, e2), "signOut" (e1, so) or "both"

Accounts == {"a", "b"}
Explicit == {"e1", "e2"}
Actors == Explicit \cup {"so"}
None == "none"
Effects == 4  \* warm profile, privacy, notification settings, delivery
Other(x) == IF x = "a" THEN "b" ELSE "a"

VARIABLES
    scenario,
    gen, active, signedOut, leaving, runtime,
    holder, waiters, ready,
    pc, target, myGen, switching, prepRt, prepOk, effects,
    soRequested, soRt, soEpoch, soGen,
    ghostStalePrepare, ghostStalePublish, ghostStaleEffect, ghostSuccessorOverride

vars == <<scenario, gen, active, signedOut, leaving, runtime, holder, waiters, ready,
          pc, target, myGen, switching, prepRt, prepOk, effects,
          soRequested, soRt, soEpoch, soGen,
          ghostStalePrepare, ghostStalePublish, ghostStaleEffect, ghostSuccessorOverride>>
actorVars == <<pc, target, myGen, switching, prepRt, prepOk, effects>>
\* scenario never changes; it rides along with the sign-out caller's captures.
soVars == <<scenario, soRequested, soRt, soEpoch, soGen>>
ghosts == <<ghostStalePrepare, ghostStalePublish, ghostStaleEffect, ghostSuccessorOverride>>

PCs == {"Idle", "Start", "Route", "LockRestore", "Prepare", "Projection", "LockPublish", "Hide", "PostWork", "Effect",
        "Done",
        "SoStart", "SoLock", "SoNative", "SuccLock"}

Init ==
    /\ scenario \in Scenarios
    /\ gen = 0 /\ active = "a" /\ signedOut = {} /\ leaving = None /\ runtime = 0
    /\ holder = None /\ waiters = <<>> /\ ready = <<>>
    /\ pc = [x \in Actors |-> "Idle"]
    /\ target = [x \in Actors |-> None]
    /\ myGen = [x \in Actors |-> 0]
    /\ switching = [x \in Actors |-> FALSE]
    /\ prepRt = [x \in Actors |-> 0]
    /\ prepOk = [x \in Actors |-> FALSE]
    /\ effects = [x \in Actors |-> 0]
    /\ soRequested = None /\ soRt = 0 /\ soEpoch = 0 /\ soGen = 0
    /\ ghostStalePrepare = FALSE /\ ghostStalePublish = FALSE
    /\ ghostStaleEffect = FALSE /\ ghostSuccessorOverride = FALSE

TypeOK ==
    /\ gen \in 0..4 /\ active \in Accounts \cup {None} /\ signedOut \subseteq Accounts
    /\ leaving \in Accounts \cup {None} /\ runtime \in 0..1
    /\ holder \in Actors \cup {None} /\ pc \in [Actors -> PCs] /\ effects \in [Actors -> 0..Effects]

(* The successor carries ownerIsCurrent (same runtime as the sign-out); explicit selections always want. *)
ShouldActivate(x) == x # "so" \/ runtime = soRt
Current(x) == gen = myGen[x]
CanPublish(x) == target[x] \notin signedOut /\ prepRt[x] = runtime
\* publishIfCurrent's allowed() and refreshActivatedAccount's isCurrent().
Allowed(x) == ShouldActivate(x) /\ Current(x) /\ CanPublish(x)
StillCurrent(x) == CanPublish(x) /\ active = target[x] /\ Current(x)

(* What the properties call stale, stated without the code's own guard: an older request, an account   *)
(* signed out or being signed out, an account no longer shown, or a replaced runtime.                     *)
Gone(x) == target[x] \in signedOut \/ target[x] = leaving
StalePublish(x) == ~Current(x) \/ Gone(x) \/ prepRt[x] # runtime \/ ~ShouldActivate(x)
StaleEffect(x) == ~Current(x) \/ Gone(x) \/ active # target[x] \/ prepRt[x] # runtime

Self == Head(ready)
Running(x) == ready # <<>> /\ Head(ready) = x
Quiet == ready = <<>>

(* Lock helpers. Handoff makes the first waiter the owner and dispatches it behind the running coroutine. *)
NextHolder == IF waiters = <<>> THEN None ELSE Head(waiters)
Woken == IF waiters = <<>> THEN <<>> ELSE <<Head(waiters)>>
ReleaseThenSuspend ==
    /\ holder' = NextHolder /\ waiters' = IF waiters = <<>> THEN <<>> ELSE Tail(waiters)
    /\ ready' = Tail(ready) \o Woken
\* lock() from a running coroutine: take a free Mutex and keep running, else queue and suspend.
LockOrQueue(x) ==
    IF holder = None
    THEN /\ holder' = x /\ UNCHANGED <<waiters, ready>>
    ELSE /\ waiters' = Append(waiters, x) /\ ready' = Tail(ready) /\ UNCHANGED holder
\* unlock() then lock() with no suspension between them: a waiter takes the Mutex first.
ReleaseThenLock(x) ==
    IF waiters = <<>>
    THEN UNCHANGED <<holder, waiters, ready>>
    ELSE /\ holder' = Head(waiters) /\ waiters' = Tail(waiters) \o <<x>>
         /\ ready' = Tail(ready) \o <<Head(waiters)>>

SetPc(x, p) == pc' = [pc EXCEPT ![x] = p]

-----------------------------------------------------------------------------
(* The coordinator. Each action runs one coroutine from where it resumed to its next suspension. *)

\* activate(): beginRequest, then beforePrepare, which reads native setup state (suspends).
Start(x) ==
    /\ Running(x) /\ pc[x] = "Start"
    /\ gen' = gen + 1 /\ myGen' = [myGen EXCEPT ![x] = gen + 1]
    /\ SetPc(x, "Route") /\ ready' = Tail(ready)
    /\ UNCHANGED <<active, signedOut, leaving, runtime, holder, waiters, target, switching, prepRt, prepOk, effects,
                   soVars, ghosts>>

\* beforePrepare returns: a replaced request stands down, else commitCurrentRequest's first withLifetime.
Routed(x) ==
    /\ Running(x) /\ pc[x] = "Route"
    /\ IF Current(x)
       THEN SetPc(x, "LockRestore") /\ LockOrQueue(x)
       ELSE SetPc(x, "Done") /\ ready' = Tail(ready) /\ UNCHANGED <<holder, waiters>>
    /\ UNCHANGED <<gen, active, signedOut, leaving, runtime, target, myGen, switching, prepRt, prepOk, effects,
                   soVars, ghosts>>

\* restoreIfCurrent: a still-wanted selection calls prepare inside the gate, else releases it.
Restore(x) ==
    /\ Running(x) /\ pc[x] = "LockRestore" /\ holder = x
    /\ IF Mutant = "noRestoreCheck" \/ (ShouldActivate(x) /\ (Mutant = "noRestoreGenCheck" \/ Current(x)))
       THEN /\ SetPc(x, "Prepare") /\ ready' = Tail(ready)
            /\ switching' = [switching EXCEPT ![x] = target[x] # active]
            /\ ghostStalePrepare' = (ghostStalePrepare \/ ~Current(x) \/ ~ShouldActivate(x))
            /\ UNCHANGED <<holder, waiters>>
       ELSE /\ SetPc(x, "Done") /\ ReleaseThenSuspend /\ UNCHANGED <<switching, ghostStalePrepare>>
    /\ UNCHANGED <<gen, active, signedOut, leaving, runtime, target, myGen, prepRt, prepOk, effects, soVars,
                   ghostStalePublish, ghostStaleEffect, ghostSuccessorOverride>>

\* After prepare: a failure releases the gate and ends; success releases it and reads the projection.
Prepared(x) ==
    /\ Running(x) /\ pc[x] = "Prepare"
    /\ SetPc(x, IF prepOk[x] THEN "Projection" ELSE "Done") /\ ReleaseThenSuspend
    /\ UNCHANGED <<gen, active, signedOut, leaving, runtime, target, myGen, switching, prepRt, prepOk, effects,
                   soVars, ghosts>>

\* stillWanted: a superseded projection stands down instead of queueing for the gate.
Projected(x) ==
    /\ Running(x) /\ pc[x] = "Projection"
    /\ IF ShouldActivate(x) /\ Current(x)
       THEN SetPc(x, "LockPublish") /\ LockOrQueue(x)
       ELSE SetPc(x, "Done") /\ ready' = Tail(ready) /\ UNCHANGED <<holder, waiters>>
    /\ UNCHANGED <<gen, active, signedOut, leaving, runtime, target, myGen, switching, prepRt, prepOk, effects,
                   soVars, ghosts>>

(* publish. An explicit selection then awaits the caller's post-activation work (startup and notification *)
(* routing pass a suspending one); the successor admits its first refresh at once (refreshAfterSignOut).  *)
Publish(x) ==
    /\ active' = target[x]
    /\ ghostStalePublish' = (ghostStalePublish \/ StalePublish(x))
    /\ ghostSuccessorOverride' =
           (ghostSuccessorOverride \/ (x = "so" /\ \E e \in Explicit : pc[e] # "Idle" /\ myGen[e] > soGen))
    /\ holder' = NextHolder /\ waiters' = IF waiters = <<>> THEN <<>> ELSE Tail(waiters)
    /\ ready' = Tail(ready) \o Woken
    \* The successor's first admission reads the state just published.
    /\ IF x # "so"
       THEN SetPc(x, "PostWork") /\ UNCHANGED <<effects, ghostStaleEffect>>
       ELSE IF CanPublish(x) /\ Current(x)
       THEN /\ SetPc(x, "Effect") /\ effects' = [effects EXCEPT ![x] = 1]
            /\ ghostStaleEffect' = (ghostStaleEffect \/ Gone(x) \/ prepRt[x] # runtime)
       ELSE /\ SetPc(x, "Done") /\ UNCHANGED <<effects, ghostStaleEffect>>

\* publishIfCurrent: allowed(), then hide old shortcuts when switching (suspends under the gate).
Admit(x) ==
    /\ Running(x) /\ pc[x] = "LockPublish" /\ holder = x
    /\ IF ~Allowed(x)
       THEN /\ SetPc(x, "Done") /\ ReleaseThenSuspend
            /\ UNCHANGED <<active, effects, ghostStalePublish, ghostStaleEffect, ghostSuccessorOverride>>
       ELSE IF switching[x]
       THEN /\ SetPc(x, "Hide") /\ ready' = Tail(ready) /\ UNCHANGED <<holder, waiters>>
            /\ UNCHANGED <<active, effects, ghostStalePublish, ghostStaleEffect, ghostSuccessorOverride>>
       ELSE Publish(x)
    /\ UNCHANGED <<gen, signedOut, leaving, runtime, target, myGen, switching, prepRt, prepOk, soVars,
                   ghostStalePrepare>>

\* After hiding shortcuts, allowed() again (#3698): the selection may have been replaced meanwhile.
Hidden(x) ==
    /\ Running(x) /\ pc[x] = "Hide"
    /\ IF Mutant = "noRecheck" \/ Allowed(x)
       THEN Publish(x)
       ELSE /\ SetPc(x, "Done") /\ ReleaseThenSuspend
            /\ UNCHANGED <<active, effects, ghostStalePublish, ghostStaleEffect, ghostSuccessorOverride>>
    /\ UNCHANGED <<gen, signedOut, leaving, runtime, target, myGen, switching, prepRt, prepOk, soVars,
                   ghostStalePrepare>>

\* refreshActivatedAccount: each refresh is admitted only for the still-current activation.
Refreshed(x) ==
    /\ Running(x) /\ pc[x] \in {"PostWork", "Effect"}
    /\ ready' = Tail(ready)
    /\ IF effects[x] < Effects /\ (Mutant = "noEffectFence" \/ (Mutant = "noPostWorkFence" /\ pc[x] = "PostWork")
                                   \/ StillCurrent(x))
       THEN /\ effects' = [effects EXCEPT ![x] = @ + 1] /\ SetPc(x, "Effect")
            /\ ghostStaleEffect' = (ghostStaleEffect \/ StaleEffect(x))
       ELSE /\ SetPc(x, "Done") /\ UNCHANGED <<effects, ghostStaleEffect>>
    /\ UNCHANGED <<gen, active, signedOut, leaving, runtime, holder, waiters, target, myGen, switching, prepRt,
                   prepOk, soVars, ghostStalePrepare, ghostStalePublish, ghostSuccessorOverride>>

(* The sign-out caller (signOutActiveAccount), reduced to what it orders around the coordinator. *)

SoStart ==
    /\ Running("so") /\ pc["so"] = "SoStart"
    /\ SetPc("so", "SoLock") /\ LockOrQueue("so")
    /\ UNCHANGED <<gen, active, signedOut, leaving, runtime, target, myGen, switching, prepRt, prepOk, effects,
                   soVars, ghosts>>

\* Owner still current under the gate: retire selections (beginRequest), then native sign-out.
SoLock ==
    /\ Running("so") /\ pc["so"] = "SoLock" /\ holder = "so"
    /\ IF active = soRequested /\ runtime = soRt /\ gen = soEpoch
       THEN /\ SetPc("so", "SoNative") /\ ready' = Tail(ready) /\ UNCHANGED <<holder, waiters>>
            /\ leaving' = soRequested
            /\ IF Mutant = "noRetire"
               THEN soGen' = gen /\ UNCHANGED gen
               ELSE gen' = gen + 1 /\ soGen' = gen + 1
       ELSE /\ SetPc("so", "Done") /\ ReleaseThenSuspend /\ UNCHANGED <<gen, leaving, soGen>>
    /\ UNCHANGED <<active, signedOut, runtime, target, myGen, switching, prepRt, prepOk, effects,
                   scenario, soRequested, soRt, soEpoch, ghosts>>

\* Native sign-out answered: success signs the account out and leaves no active account, then the
\* successor takes the gate (activateAfterSignOutIfCurrent); failure keeps the account and ends.
SoNative ==
    /\ Running("so") /\ pc["so"] = "SoNative"
    /\ leaving' = None
    /\ IF prepOk["so"]
       THEN /\ signedOut' = signedOut \cup {soRequested} /\ active' = None
            /\ SetPc("so", "SuccLock") /\ ReleaseThenLock("so")
       ELSE /\ SetPc("so", "Done") /\ ReleaseThenSuspend /\ UNCHANGED <<signedOut, active>>
    /\ UNCHANGED <<gen, runtime, target, myGen, switching, prepRt, prepOk, effects, soVars, ghosts>>

\* Under the gate: no account shown, owner current, and the retirement still newest (beginRequestIfCurrent).
\* Then the gate is released and beforePrepare suspends, as for a selection.
SuccLock ==
    /\ Running("so") /\ pc["so"] = "SuccLock" /\ holder = "so"
    /\ IF active = None /\ runtime = soRt /\ (gen = soGen \/ Mutant = "successorBegin")
       THEN /\ gen' = gen + 1 /\ myGen' = [myGen EXCEPT !["so"] = gen + 1]
            /\ SetPc("so", "Route")
       ELSE /\ SetPc("so", "Done") /\ UNCHANGED <<gen, myGen>>
    /\ ReleaseThenSuspend
    /\ UNCHANGED <<active, signedOut, leaving, runtime, target, switching, prepRt, prepOk, effects, soVars, ghosts>>

Step(x) ==
    \/ Start(x) \/ Routed(x) \/ Restore(x) \/ Prepared(x) \/ Projected(x) \/ Admit(x) \/ Hidden(x) \/ Refreshed(x)
SignOutStep == SoStart \/ SoLock \/ SoNative \/ SuccLock

-----------------------------------------------------------------------------
(* The environment acts only while every coroutine is suspended. *)

InFlight == \E x \in Actors : pc[x] \notin {"Idle", "Done"}

\* The user picks an account (e2 only after e1, which removes a symmetric copy).
Select(x, t) ==
    /\ Quiet /\ pc[x] = "Idle" /\ (x = "e2" => pc["e1"] # "Idle" /\ scenario # "signOut")
    /\ target' = [target EXCEPT ![x] = t] /\ SetPc(x, "Start") /\ ready' = <<x>>
    /\ UNCHANGED <<gen, active, signedOut, leaving, runtime, holder, waiters, myGen, switching, prepRt, prepOk,
                   effects, soVars, ghosts>>

\* The user signs out of the shown account; the caller captures its owner before taking the gate.
SignOut ==
    /\ Quiet /\ pc["so"] = "Idle" /\ active # None /\ scenario # "selections"
    /\ soRequested' = active /\ soRt' = runtime /\ soEpoch' = gen
    /\ target' = [target EXCEPT !["so"] = Other(active)] /\ SetPc("so", "SoStart") /\ ready' = <<"so">>
    /\ UNCHANGED <<gen, active, signedOut, leaving, runtime, holder, waiters, myGen, switching, prepRt, prepOk,
                   effects, scenario, soGen, ghosts>>

\* prepare returns; success restores a signed-out account's sign-in and captures the runtime.
PrepareDone(x, ok) ==
    /\ Quiet /\ pc[x] = "Prepare"
    /\ prepOk' = [prepOk EXCEPT ![x] = ok] /\ prepRt' = [prepRt EXCEPT ![x] = runtime]
    /\ signedOut' = IF ok THEN signedOut \ {target[x]} ELSE signedOut
    /\ ready' = <<x>>
    /\ UNCHANGED <<gen, active, leaving, runtime, holder, waiters, pc, target, myGen, switching, effects,
                   soVars, ghosts>>

\* The setup read, the projection read, shortcut hiding, the post-activation work or a refresh returns.
Answer(x) ==
    /\ Quiet /\ pc[x] \in {"Route", "Projection", "Hide", "PostWork", "Effect"}
    /\ ready' = <<x>>
    /\ UNCHANGED <<gen, active, signedOut, leaving, runtime, holder, waiters, actorVars, soVars, ghosts>>

\* Native sign-out returns (prepOk["so"] carries its outcome).
SignOutDone(ok) ==
    /\ Quiet /\ pc["so"] = "SoNative"
    /\ prepOk' = [prepOk EXCEPT !["so"] = ok] /\ ready' = <<"so">>
    /\ UNCHANGED <<gen, active, signedOut, leaving, runtime, holder, waiters, pc, target, myGen, switching,
                   prepRt, effects, soVars, ghosts>>

\* Runtime recovery replaces the native runtime once while work is in flight.
ReplaceRuntime ==
    /\ Quiet /\ runtime = 0 /\ InFlight
    /\ runtime' = 1
    /\ UNCHANGED <<gen, active, signedOut, leaving, holder, waiters, ready, actorVars, soVars, ghosts>>

Environment ==
    \/ \E x \in Explicit, t \in Accounts : Select(x, t)
    \/ SignOut
    \/ \E x \in Actors, ok \in BOOLEAN : PrepareDone(x, ok)
    \/ \E x \in Actors : Answer(x)
    \/ \E ok \in BOOLEAN : SignOutDone(ok)
    \/ ReplaceRuntime

Next == (\E x \in Actors : Step(x)) \/ SignOutStep \/ Environment

\* The main thread runs dispatched coroutines, and native calls and the reader's answers eventually return.
Fairness ==
    /\ \A x \in Actors : WF_vars(Step(x))
    /\ WF_vars(SignOutStep)
    /\ \A x \in Actors : WF_vars(\E ok \in BOOLEAN : PrepareDone(x, ok))
    /\ \A x \in Actors : WF_vars(Answer(x))
    /\ WF_vars(\E ok \in BOOLEAN : SignOutDone(ok))

Spec == Init /\ [][Next]_vars /\ Fairness
UnfairSpec == Init /\ [][Next]_vars

-----------------------------------------------------------------------------
(* Properties *)

\* No account is restored for a selection that was replaced, signed out from or lost its runtime owner.
NoStalePrepare == ~ghostStalePrepare
\* Only the newest selection publishes, and never an account signed out (or being signed out) or a stale runtime.
NoStalePublish == ~ghostStalePublish
\* No refresh runs for an account that is no longer shown, is signed out or being signed out, or was replaced.
NoStaleEffect == ~ghostStaleEffect
\* The automatic successor never publishes after the user picked an account during the sign-out.
SuccessorYields == ~ghostSuccessorOverride
\* The Mutex has one owner, its waiters are distinct, and a waiting coroutine is not also running.
LockConsistent ==
    /\ \A i \in 1..Len(waiters) : waiters[i] # holder
    /\ Cardinality({waiters[i] : i \in 1..Len(waiters)}) = Len(waiters)
    /\ \A x \in Actors : pc[x] \in {"Prepare", "Hide", "SoNative"} /\ Quiet => holder = x

AllSettled == \A x \in Actors : pc[x] \in {"Idle", "Done"}
\* Once everything settles, the newest selection is shown if it could be: prepared, kept and still signed in.
NewestSelectionWins ==
    AllSettled /\ holder = None =>
        \A e \in Explicit :
            (pc[e] = "Done" /\ Current(e) /\ prepOk[e] /\ CanPublish(e)) => active = target[e]
Terminates == <>[]AllSettled

\* Reachability witnesses: each must be violated, so the properties above are not vacuous.
WitnessSupersededDuringHide == ~(\E x \in Actors : pc[x] = "Hide" /\ ~Current(x) /\ Quiet)
WitnessSuccessorPublished == ~(pc["so"] = "Effect")
\* The successor is about to stand down: the owner is current and nothing is shown, but a newer selection began.
WitnessSuccessorYields ==
    ~(Running("so") /\ pc["so"] = "SuccLock" /\ holder = "so" /\ active = None /\ runtime = soRt
      /\ \E e \in Explicit : myGen[e] > soGen)
\* The sign-out succeeded and its successor stood down, and a newer selection restored the signed-out account and
\* published it (it could publish only after its prepare restored the sign-in).
WitnessSignedOutReselected ==
    ~(pc["so"] = "Done" /\ prepOk["so"] /\ myGen["so"] = 0
      /\ \E e \in Explicit : pc[e] = "Effect" /\ target[e] = soRequested /\ myGen[e] > soGen /\ soGen > 0)
WitnessRefreshCut == ~(\E x \in Actors : pc[x] = "Done" /\ effects[x] \in 1..(Effects - 1))
\* A selection replaced while beforePrepare reads stands down there.
WitnessRouteStandsDown == ~(\E x \in Actors : pc[x] = "Route" /\ ~Current(x) /\ Quiet)
\* The first refresh admission matters: the activation can be replaced during the post-activation work.
WitnessPostWorkCut == ~(\E x \in Explicit : pc[x] = "PostWork" /\ ~StillCurrent(x) /\ Quiet)
\* Unlock-then-lock after native sign-out lets a selection queued behind it take the gate first.
WitnessSuccessorRequeued == ~(Quiet /\ pc["so"] = "SuccLock" /\ holder \in Explicit)
=============================================================================
