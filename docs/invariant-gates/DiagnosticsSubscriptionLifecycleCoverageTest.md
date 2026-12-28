# DiagnosticsSubscriptionLifecycleCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/settings/DiagnosticsSubscriptionLifecycleCoverageTest.kt)

## Invariant

The Diagnostics screen reads native events only through `streamDiagnosticEvents`, which keeps the subscription as soon as it is acquired and releases it once, outside cancellation, on every exit.

## Owning primitive or boundary

`ui/settings/DiagnosticsScreen.kt` and `ui/settings/DiagnosticEventStream.kt`
