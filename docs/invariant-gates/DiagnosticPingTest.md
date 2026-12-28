# DiagnosticPingTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/settings/DiagnosticPingTest.kt)

## Invariant

The throwaway chat of a diagnostics ping is archived once it exists, including when the send fails or the screen closes while the ping runs. The send's own failure is the one reported. The Diagnostics screen creates, sends and archives only through this helper.

## Owning primitive or boundary

`ui/settings/DiagnosticPing.kt` (`pingThroughThrowawayChat`)
