# ChatListOpenWithoutLoadingScreenTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/navigation/ChatListOpenWithoutLoadingScreenTest.kt)

## Invariant

The conversation screen shows its composer while the transcript is blank and the first page or its initial anchor is pending, including an existing direct chat opened from a profile. `TwoPaneProfileMessageOpenTest` checks the same open beside the chat list on a wide screen. The tail, oldest unread, in-page or older search match, and warmed cards reveal at their prepared position. Empty chats keep their roster gate, and notification opens keep their loading overlay.

## Owning primitive or boundary

`ui/conversation/ConversationScreen.kt`, `ConversationTranscriptReveal.kt`, `ui/navigation/ProfileLastMessageReveal.kt` and the transcript loading overlays
