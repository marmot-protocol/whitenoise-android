# ColdChatOutboundActionsCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/ColdChatOutboundActionsCoverageTest.kt)

## Invariant

Cold positively seeded active member chats admit voice recording, attachment queuing, stickers, polls, Wave, group-system reactions, and message edits immediately via `canSendWithSeededMembership` without waiting for `membersVerified`, while preserving `inviteAcceptanceResolutionPending`, `showsBlockedLeave`, `outboundBlockedByBlockOrInvite`, `window.allowsSend`, and verified-only `deleteCapabilityFor`.

## Owning primitive or boundary

`state/ConversationControllerMessagePolicy.kt` `canSendWithSeededMembership` and composer/timeline action owners
