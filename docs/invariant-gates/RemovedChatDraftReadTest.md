# RemovedChatDraftReadTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/media/editor/RemovedChatDraftReadTest.kt)

## Invariant

A plain draft read of a chat MarmotKit no longer knows reports no draft, so deleting that draft counts as done and startup photo-editor reconciliation still settles every other chat and reclaims the removed chat's sources; a write to it, and any other native read failure, keeps its error.

## Owning primitive or boundary

`media/editor/MessageDraftGateway.kt` `MarmotMessageDraftGateway.read` and its `MessageDraftRepository` callers
