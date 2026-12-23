# DeviceLinkRequestPresentationCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/DeviceLinkRequestPresentationCoverageTest.kt)

## Invariant

A link request is presented only after the user taps its chat-list notice, never by itself and never while the shell is blocked; repeated requests stay one notice.

## Owning primitive or boundary

`state/DeviceLinkRequests.kt` `DeviceLinkRequestQueue.open` and `DeviceLinkRequestWatcher.open`, called only from `ui/devices/DeviceLinkRequestNotice.kt`
