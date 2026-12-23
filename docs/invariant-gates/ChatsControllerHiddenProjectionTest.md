# ChatsControllerHiddenProjectionTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/ChatsControllerHiddenProjectionTest.kt)

## Invariant

While a conversation covers the chat list and MDK's attention total is Ready, row updates skip the full projection, keep the badge on the native total and project the latest rows once on return; without a Ready total the hidden projection still feeds the badge.

## Owning primitive or boundary

`ChatsController.recompute`, `deferHiddenRecompute` in `state/ChatsControllerRows.kt` and the `WhiteNoise.chatList.projection` trace in `state/ChatsControllerProjection.kt`
