# AndroidBackupPolicyCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/AndroidBackupPolicyCoverageTest.kt)

## Invariant

The application opts out of backup and every cloud backup and device transfer rule section excludes all app data domains.

## Owning primitive or boundary

`AndroidManifest.xml` and its two platform backup XML resources
