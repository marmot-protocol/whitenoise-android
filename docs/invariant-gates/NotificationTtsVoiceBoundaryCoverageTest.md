# NotificationTtsVoiceBoundaryCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/notifications/NotificationTtsVoiceBoundaryCoverageTest.kt)

## Invariant

Notification action PendingIntents bind the full action tuple with an HMAC signature over a live revocable `NotificationTapTokens` entry, keep `FLAG_MUTABLE` strictly on signed `REPLY`, run `readableInboundIntent` and the cheap action/URI/signature envelope check before `goAsync()` followed by off-main signature/URI verification before dispatch, and revoke tokens on dismissal, sign-out and wipe. `TtsPlaybackForegroundService`, its `MediaSession` callback and `ttsHistoryPagerFor` require authentication on lock-screen play/skip and gate them on unlocked device and monotonic `elapsedRealtime()` App Lock admission while keeping pause/stop available. `VoicePlaybackController` stops and clears `durationCache` on account switch, sign-out/wipe, App Lock and task removal, and `PlaybackTransportBar` and voice review drafts scope playback to `activeAccountRef`.

## Owning primitive or boundary

`notifications/NotificationInteractionFactory.kt`, `notifications/NotificationAction.kt`, `notifications/NotificationActionReceiver.kt`, `audio/tts/TtsPlaybackForegroundService.kt`, `state/AppLockController.kt`, `audio/VoicePlaybackController.kt`, `ui/conversation/PlaybackTransportBar.kt`, `ui/conversation/composer/VoiceRecordingReview.kt`
