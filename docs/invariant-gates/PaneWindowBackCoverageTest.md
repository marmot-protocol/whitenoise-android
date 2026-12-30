# PaneWindowBackCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/navigation/PaneWindowBackCoverageTest.kt)

## Invariant

A bottom sheet or dialog opened from a chat pane handles system Back in its own window (any inner step first, then it closes), while a hidden pane receives no Back. No production code provides `LocalNavigationEventDispatcherOwner` directly, because every window opened below would inherit it. [ChatPaneSheetBackAndroidTest](../../app/src/androidTest/java/dev/ipf/whitenoise/android/ui/navigation/ChatPaneSheetBackAndroidTest.kt) proves it with the real Back key on a device.

## Owning primitive or boundary

`ChatPaneBackScope` in `ui/navigation/TwoPaneChatLayout.kt`
