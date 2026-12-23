# ComposeHotPathJankCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/ComposeHotPathJankCoverageTest.kt)

## Invariant

Typing in `ComposerBar` updates the recipient label and Send without recomposing outer chrome or running `composerModelSendCheck` in `ComposerBar`'s outer scope; `GroupSystemRow` and `membershipVisibleDraw` track placement without per-scroll-frame snapshot writes; shared scroll containers default to masked fades while verified full-screen hosts explicitly pass their matching opaque backdrop; video and pending visual tiles decode at bucketed `ThumbnailDecodeRequest` sizes and `SharedMediaTileGrid` assigns distinct `contentType` values; startup flags persist off-main with `apply()`, `WarmResumeUsefulSurface` reports fully drawn via `ReportDrawnWhen`, and `BaselineProfileGenerator` exercises `scrollChatList()`.

## Owning primitive or boundary

`ui/conversation/composer/ComposerBar.kt`, `ComposerModelSendCheck.kt`, `ui/conversation/GroupSystemRow.kt`, `MembershipVisibleDraw.kt`, `ui/common/WhiteNoiseScrollContainers.kt`, `ScrollEdgeFade.kt`, `ui/settings/SettingsLayout.kt`, `ui/medialibrary/SharedMediaTileGrid.kt`, `MediaLibrary.kt`, `ui/chats/GlobalAttachmentBrowser.kt`, `ui/group/GroupDetailsOverview.kt`, `GroupDetailsMembersPage.kt`, `ui/conversation/media/ReceivedVideoPoster.kt`, `MediaPending.kt`, `ui/common/StateScreens.kt`, `state/AppState.kt`, `state/NotificationAskMoment.kt`, `benchmark/BaselineProfileGenerator.kt`
