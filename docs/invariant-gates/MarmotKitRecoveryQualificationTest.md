# MarmotKitRecoveryQualificationTest

[Test](../../app/src/androidTest/java/dev/ipf/whitenoise/android/state/MarmotKitRecoveryQualificationTest.kt)

## Invariant

Deleting one local group does not interrupt bidirectional peer traffic in another healthy group, including after reopening the receiver; the deleted group stays absent.

## Owning primitive or boundary

Published MarmotKit binding and MDK-owned local deletion, persisted runtime state and receive lifecycle
