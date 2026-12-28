# StalenessGuardCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/StalenessGuardCoverageTest.kt)

## Invariant

Every suspend-then-publish path is guarded by the shared latest-wins primitive or carries a reasoned exemption; pending group change reads recheck conversation ownership before guarded publication.

## Owning primitive or boundary

Shared latest-wins staleness guard
