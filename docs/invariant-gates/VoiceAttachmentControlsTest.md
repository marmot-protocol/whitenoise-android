# VoiceAttachmentControlsTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/VoiceAttachmentControlsTest.kt)

## Invariant

Voice-note cards keep their play/pause control, >=48 dp seek target across 100% and scaled text (in-app Large/Extra Large and system 200%) at both 1:1 and group bubble widths, uncut reading-order time label (up to 59:59 / 59:59), and playback speed pill visible inside card bounds without overlap in LTR and RTL, preserve single-row layout whenever all controls fit with a >=48 dp seek target, and hold card height constant across download, ready, paused, and playing phases.

## Owning primitive or boundary

`VoiceAttachmentLayout` in `ui/conversation/media/VoiceAttachmentLayout.kt` and `VoiceAttachmentContent` in `ui/conversation/media/MediaVoice.kt`
