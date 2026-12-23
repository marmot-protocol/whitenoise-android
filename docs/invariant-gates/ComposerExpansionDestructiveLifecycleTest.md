# ComposerExpansionDestructiveLifecycleTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/ComposerExpansionDestructiveLifecycleTest.kt)

## Invariant

Detached dictation checks staged attachments before transport, hands off at MDK's durable local admission rather than relay publication, and respects typed native acceptance, edit/reply changes reject the captured send, and only a pre-pending refusal releases its dispatch claim.

## Owning primitive or boundary

`state/DraftSend.kt`, `state/ConversationDictationReplyTargetResolution.kt`, `state/AppConversationDictation.kt` and `state/AppState.kt`
