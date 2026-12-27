# AutomaticAvStartupRetryTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/media/sandbox/AutomaticAvStartupRetryTest.kt)

## Invariant

A visible file probe gets one independent turn at the back of the queue if connection or identity times out before dispatch. It stays in its original session and waits for the previous worker to retire. A row that leaves the screen loses its retry. A worker refusal or a timeout after dispatch does not trigger a startup retry. [Device tests](../../app/src/androidTest/java/dev/ipf/whitenoise/android/media/sandbox/AutomaticAvStartupRetryDeviceTest.kt) delay a real connection and check the returned poster and voice length.

## Owning primitive or boundary

`media/sandbox/AutomaticAvRequests.kt` and `media/sandbox/IsolatedAutomaticAvTransport.kt`
