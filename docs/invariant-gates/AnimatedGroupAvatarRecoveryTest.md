# AnimatedGroupAvatarRecoveryTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/common/AnimatedGroupAvatarRecoveryTest.kt)

## Invariant

A visible group resumes after explicit-viewer preemption using retained bytes; replacing or backgrounding its owner cancels pending recovery and closes its drawable.

## Owning primitive or boundary

Group playback in `ui/common/AnimatedProfileAvatar.kt`
