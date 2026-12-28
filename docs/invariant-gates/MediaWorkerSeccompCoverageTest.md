# MediaWorkerSeccompCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/media/sandbox/MediaWorkerSeccompCoverageTest.kt)

## Invariant

Each of the four isolated media workers stacks the mandatory TSYNC process-creation seccomp filter before untrusted input reaches a decoder: the still-image and animation workers load the codec-free filter library before returning their binder, the FFmpeg workers load the engine before opening a descriptor, both libraries refuse to load if the install fails, and the app zygote never installs it.

## Owning primitive or boundary

`media/sandbox/MediaProcessRestriction.kt`, `NativeMediaEngine.ensureLoaded`, the four worker services and `native/media-decoder/process_restriction.h`
