# ChatUpgradeMigrationTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/ChatUpgradeMigrationTest.kt)

## Invariant

A verified replacement carries device choices across restarts and retries writes after transient failures in the same session, including after a background notification, without overwriting newer successor choices, moving another account's data or reviving a revoked pin.

[Background account startup test](../../app/src/test/java/dev/ipf/whitenoise/android/state/ChatUpgradeBackgroundRecoveryTest.kt)

[Deferred voice draft test](../../app/src/test/java/dev/ipf/whitenoise/android/state/ChatUpgradeVoiceDraftTest.kt)

## Owning primitive or boundary

`state/ChatUpgrade.kt` and `state/ChatUpgradeResources.kt`
