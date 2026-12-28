# ChatUpgradeMigrationTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/ChatUpgradeMigrationTest.kt)

## Invariant

A verified replacement carries device choices across restarts without overwriting successor choices, moving a different account or reviving a revoked pin.

## Owning primitive or boundary

`state/ChatUpgrade.kt` and `state/ChatUpgradeResources.kt`
