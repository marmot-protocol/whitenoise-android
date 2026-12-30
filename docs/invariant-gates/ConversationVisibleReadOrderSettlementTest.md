# ConversationVisibleReadOrderSettlementTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/ConversationVisibleReadOrderSettlementTest.kt)

## Invariant

A native read can settle the same visible tail even when its cursor has a lower timestamp than the previous one. The transient overlay stays until the guarded keyed refresh answers, and that lookup cannot overwrite a newer unseen mention or a manual unread reminder (#5897). A read result that arrives after a newer read has succeeded is dropped, with or without a bound Chats list, so it cannot bring cleared badges back.

## Owning primitive or boundary

`reconcileMarkReadChatListRow` in `state/ChatListReadState.kt` and `applyMarkReadChatListRowWithSettlement` in `state/AttachedChatListReadOverlay.kt`; `applySuccessfulVisibleRead` in `state/ConversationControllerReadState.kt`
