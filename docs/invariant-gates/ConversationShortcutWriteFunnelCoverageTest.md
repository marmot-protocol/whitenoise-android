# ConversationShortcutWriteFunnelCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/notifications/ConversationShortcutWriteFunnelCoverageTest.kt)

## Invariant

Every production `pushDynamicShortcut`, `updateShortcuts` and `requestPinShortcut` call goes through the counted write funnel, so Direct Share and pinned-shortcut refreshes that skip unchanged writes always learn that another path rewrote a shortcut whose icon or Person the platform readback cannot show (#4847).

## Owning primitive or boundary

`notifications/ConversationShortcutWrites.kt`
