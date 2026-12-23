# CreationDiagnosticPrivacyCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/diagnostics/CreationDiagnosticPrivacyCoverageTest.kt)

## Invariant

Creation and invitation records validate every dynamic value before release logging, reject private exception text and remain independent of private recording consent.

## Owning primitive or boundary

`diagnostics/DmCreationDiagnostics.kt` shared sink
