# RetainedAvatarNavigationCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/common/RetainedAvatarNavigationCoverageTest.kt)

## Invariant

Recently visible rows expose their known pictures through scroll reversal and on the first commit after Back under LRU eviction. Pins remain bounded and retire on owner changes, cache clear and authoritative selection changes. The retained window accepts known or completed pixels and leaves speculative decodes to chat-row residency. The companion `ChatListAvatarReturnScreenshotTest` exercises both paths with the real shell.

## Owning primitive or boundary

`ui/common/PreparedGroupAvatarContent.kt` and `ui/navigation/MainShell.kt`
