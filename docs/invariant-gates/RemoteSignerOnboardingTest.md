# RemoteSignerOnboardingTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/RemoteSignerOnboardingTest.kt)

## Invariant

ONB-029. A failed local disconnect remains retryable on the affected account, including when a restart leaves no signer handle. A missing remote reply still permits completed local removal.

## Owning primitive or boundary

`state/AppStateRemoteSigners.kt` and `state/RemoteSignerStatus.kt`
