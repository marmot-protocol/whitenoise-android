# ActionColorSurfaceCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/ActionColorSurfaceCoverageTest.kt)

## Invariant

Action, unread and bubble colours resolve through the active account's action token, and colour drafts never leak across accounts, chats or themes.

## Owning primitive or boundary

Account action colour token and `ui/settings/ChatBubbleColorsScreen.kt` drafts
