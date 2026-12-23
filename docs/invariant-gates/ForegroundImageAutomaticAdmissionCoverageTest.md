# ForegroundImageAutomaticAdmissionCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/ForegroundImageAutomaticAdmissionCoverageTest.kt)

## Invariant

Single-image bubbles and album tiles gate uncached automatic network fetches through the live `AutomaticAttachmentPolicy`, source/trust checks, and applied `NativeAttachmentPermissions`, stay pending through temporary revocation-window refusals and resume automatically in an open chat when permission applies (including Wi-Fi validation and Battery Saver / Data Saver recovery), preserve cached rendering and manual taps, keep real transfer failures on Retry, and distinguish transfer failures from preview decode failures in diagnostics.

## Owning primitive or boundary

`state/ForegroundAutomaticAttachmentAdmission.kt`, `state/NativeAttachmentPermissions.kt`, `ui/conversation/media/ForegroundImageAutomaticAdmission.kt`, `ui/conversation/media/MediaImageFirstFrameHelpers.kt`, `ui/conversation/media/MediaImageBubbles.kt`, `ui/conversation/media/AttachmentDownloadPolicy.kt`
