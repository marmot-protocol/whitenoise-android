# BlockedLinkRequestCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/BlockedLinkRequestCoverageTest.kt)

## Invariant

A link request refused because of an earlier answer raises one notice that says so. It never opens, never comes before an open request, and stays away for that sign-in once dismissed.

## Owning primitive or boundary

`state/BlockedLinkRequests.kt` `blockedSlot` and `BlockedLinkNotices`, used by `DeviceLinkRequestQueue.notice` and `DeviceLinkRequestWatcher.dismiss`
