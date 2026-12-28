# DockedBottomPanelCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/common/DockedBottomPanelCoverageTest.kt)

## Invariant

In-chat search and message selection render on the shared rounded bottom panel. The docked tint stays on reviewed surfaces, and AMOLED outlines on Material surfaces follow a nonrectangular shape.

## Owning primitive or boundary

`ui/common/BottomPanelSurface.kt`, `ui/chats/ChatListTopBar.kt` `ConversationSearchNavBar` and `ui/conversation/MessageSelectionBottomBar.kt`
