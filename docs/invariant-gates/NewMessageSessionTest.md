# NewMessageSessionTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/newchat/NewMessageSessionTest.kt)

## Invariant

Within one picker session, New Message starts at most one speculative prewarm for a stable resolved recipient query, account, and runtime. Chat revision changes refresh the existing direct-chat lookup and do not cancel or restart that prewarm. Recipient replacement or screen disposal cancels pending work. Tap-time authority and native validation remain in effect.

[DmPreparationEffectOwnershipTest](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/newchat/DmPreparationEffectOwnershipTest.kt)

## Owning primitive or boundary

The Android `NewMessageRecipientPreparationCoordinator` and `NewChatFlow` boundary owns the speculative prewarm lifecycle, direct-chat lookup refreshes, and cancellation of pending work in a New Message picker session.
