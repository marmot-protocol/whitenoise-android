# StartupDiagnosticsPromptStateTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/settings/StartupDiagnosticsPromptStateTest.kt)

## Invariant

A startup read-error prompt closes after a settled receipt is recovered; failed dismissal remains retryable in either hide/write completion order, and retries skip already-saved choices.

## Owning primitive or boundary

`ui/settings/StartupDiagnosticsCloseState.kt`
