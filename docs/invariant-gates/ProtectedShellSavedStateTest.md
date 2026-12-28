# ProtectedShellSavedStateTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/navigation/ProtectedShellSavedStateTest.kt)

## Invariant

Visible account/runtime changes preserve live shell routing state; suspended snapshots cannot cross retired owners or same-frame visibility changes.

## Owning primitive or boundary

`ui/navigation/ProtectedShellSavedState.kt` live and suspended saved-state ownership
