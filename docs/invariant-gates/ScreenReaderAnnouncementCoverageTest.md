# ScreenReaderAnnouncementCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/ScreenReaderAnnouncementCoverageTest.kt)

## Invariant

Events a screen reader cannot see are spoken: a live append announces only chat and thread messages someone else sent, naming a single sender and counting a burst, while a replaced timeline stays silent; the voice recorder announces only that it stopped, once the microphone is released.

## Owning primitive or boundary

`ui/conversation/ConversationArrivalAnnouncement.kt`, its call in `tailFollowAndFocusEffects` in `ui/conversation/ConversationScreen.kt`, and `voiceRecordingAnnouncementRes` in `ui/conversation/composer/VoiceRecordingLifecycle.kt`
