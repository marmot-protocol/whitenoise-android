# MediaSourceRegistrationTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/media/sandbox/MediaSourceRegistrationTest.kt)

## Invariant

Both AV and still-image `MediaSourceAccess` sources synchronize lazy watchdog timer creation against `close()` so retirement before registration never initializes a leaked scheduler, starts provider work, or retains provider admission.

## Owning primitive or boundary

`media/sandbox/MediaSourceAccess.kt` (`registerTimeout`, `close`)
