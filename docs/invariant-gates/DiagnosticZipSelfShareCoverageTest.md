# DiagnosticZipSelfShareCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/share/DiagnosticZipSelfShareCoverageTest.kt)

## Invariant

A diagnostic ZIP this process staged and offered to the share chooser is admitted back into White Noise as one private copy with its exact bytes, read from the verified file, never through the provider. Any other URI on the app's own FileProvider, a user-prefixed authority, a cleared, rotated or forgotten export, and a missing, replaced or symlinked archive stay rejected.

## Owning primitive or boundary

`state/StagedDiagnosticExports.kt`, `state/AuditLogShare.kt` and `share/ShareFileImporter.kt`
