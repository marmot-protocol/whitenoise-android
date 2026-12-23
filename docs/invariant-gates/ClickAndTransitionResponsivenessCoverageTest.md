# ClickAndTransitionResponsivenessCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/ClickAndTransitionResponsivenessCoverageTest.kt)

## Invariant

Entering popups, dialogs, sheets, pages, and conversation routes accept taps immediately while closing/departing slots remain guarded; dialog confirm/choice and `SheetTerminalMotion.close` dispatch actions immediately on tap without double-fire; `DialogWindowMotion` sets window dim once without per-frame relayout IPCs; settled conversation routes return `canMorph == false` for zero overdraw; `ConversationExitCoordinator` exits immediately with an open IME while requesting hide; folder chip selection runs synchronously ahead of async avatar prewarm; and search reveal skips steady-state software `Picture` double-draws while shared dialog, theme, menu, and selection hot paths avoid redundant allocations and subcomposition.

## Owning primitive or boundary

`ui/navigation/RouteTransitionSurfaces.kt`, `ui/design/PopupSurfaceMotion.kt`, `ui/common/SurfaceMotion.kt`, `ui/common/AnimatedAlertDialog.kt`, `ui/common/WhiteNoiseDialogs.kt`, `ui/common/ConfirmDialog.kt`, `ui/common/WhiteNoiseChoicePage.kt`, `ui/common/SheetTerminalMotion.kt`, `ui/common/WhiteNoiseEntityPickerSheet.kt`, `ui/conversation/ConversationExitCoordinator.kt`, `ui/chats/ChatListAvatarLookahead.kt`, `ui/common/SearchExpandReveal.kt`, `ui/common/WhiteNoiseMenus.kt`, `ui/common/WhiteNoiseSelection.kt`, `ui/theme/Theme.kt`
