# IncomingAttachmentSchedulingCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/IncomingAttachmentSchedulingCoverageTest.kt)

## Invariant

Every MDK attachment category reaches its own policy row. Receipt scheduling runs before mute and post eligibility and off the posting path, a policy refresh widens waiting work before the native runtime exists, narrowing and sweeps share the constraint lock, and the receipt loop retries and contains its failures. Per-type queuing, live-policy admission, network holds and widening are owned by `IncomingAttachmentAutoDownloadTest`, `DurableAutomaticAttachmentAdmissionTest`, `AttachmentDownloadWorkerTransferTest` and `AutomaticAttachmentNetworkWaitsTest`.

## Owning primitive or boundary

Receipt scheduling in `state/AppStateNotificationContent.kt`, the permission refresh in `state/AppAttachmentPermissionRefresh.kt` and the narrowed-wait registry in `state/AutomaticAttachmentNetworkWaits.kt`
