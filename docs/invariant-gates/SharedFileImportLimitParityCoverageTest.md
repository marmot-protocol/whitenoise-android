# SharedFileImportLimitParityCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/share/SharedFileImportLimitParityCoverageTest.kt)

## Invariant

External share import, private provider recovery and destination shelves share native file-backed limits, bounded image inputs and storage reserves without retaining whole files in memory.

## Owning primitive or boundary

`share/ShareImportLimits.kt`, `ShareFileImporter.kt`, `PrivateShareFiles.kt` and `ShareStaging.kt`
