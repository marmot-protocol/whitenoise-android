# AutomaticAvLineWaitTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/media/sandbox/AutomaticAvLineWaitTest.kt)

## Invariant

A video preview or voice length on screen, in a chat or in Manage storage, keeps its place in the automatic media line until its turn, however long that takes, and gives it up when it leaves the screen. This includes the time the worker ahead needs to close; requests with a time limit still go first. The time limit on each decode still applies, so a worker that never answers cannot hold the line. Every place that decodes for a tile on screen follows this rule.

## Owning primitive or boundary

`media/sandbox/AutomaticAvLane.kt`
