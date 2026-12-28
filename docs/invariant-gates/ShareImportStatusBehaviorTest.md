# ShareImportStatusBehaviorTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/share/ShareImportStatusBehaviorTest.kt)

## Invariant

Accepted import cancellation survives producer completion until exit; a replacement request revokes the old cancellation.

## Owning primitive or boundary

`ui/share/ShareImportStatus.kt`
