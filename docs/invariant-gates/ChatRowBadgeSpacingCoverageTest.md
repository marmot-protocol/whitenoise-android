# ChatRowBadgeSpacingCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/ChatRowBadgeSpacingCoverageTest.kt)

## Invariant

Settled unread hosts match the actual shared badge width, keep compact mention/delivery gaps and return unused space to production previews in both directions and motion policies.

## Owning primitive or boundary

`ui/chats/ChatUnreadBadgeMotion.kt` and `ChatRowLayout.kt`
