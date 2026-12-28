# PendingTextForwardCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/messages/PendingTextForwardCoverageTest.kt)

## Invariant

A pending text send forwards its accepted body from the message menu and the selection bar as a fresh destination message, its open picker keeps that snapshot when the source fails, a mixed batch picker keeps the payloads it opened with, a sent message with an edit in flight is not treated as a pending send, a batch holding a pending send offers only Copy and Forward, and pending media blocks the whole batch forward.

## Owning primitive or boundary

`MessageProjector.pendingForwardEligibility` and its bubble and batch callers
