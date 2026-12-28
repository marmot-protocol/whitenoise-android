# AnimationAdmissionTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/media/sandbox/AnimationAdmissionTest.kt)

## Invariant

Group waiters acquire only after confirmed worker death, yield priority to explicit viewers, and cancellation cannot consume a future lease.

## Owning primitive or boundary

`media/sandbox/AnimationAdmission.kt`
