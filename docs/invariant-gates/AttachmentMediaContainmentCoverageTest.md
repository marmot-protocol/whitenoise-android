# AttachmentMediaContainmentCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/media/sandbox/AttachmentMediaContainmentCoverageTest.kt)

## Invariant

Automatic posters, waveforms and attachment playback or transcription use isolated software decoding. Automatic retirement asks for process identity first, file URIs bypass provider admission, and frame-threaded video can raise the packet count within the fixed byte cap. Platform parser fixtures stay outside release source, and app dependencies exclude unused Media3 parser modules. Decoded stills are normalized to the `ARGB_8888` layout the host reads before the worker copies them out.

`AttachmentMediaContainmentCoverageTest` also requires a verified recognition
session to report readiness before sending attachment PCM. Received-audio
recognition uses the isolated decoder's duration and allows bounded pipe
backpressure after audio starts flowing.

## Owning primitive or boundary

`IsolatedMediaDecoder`, `WorkerBitmapOutput`, `MediaAvDecodeService`, `IsolatedAutomaticAvTransport`, `MediaSourceAccess`, native `readPreferred`, `localVideoPlayer`, `NostrVideoPlayer`, `VoicePlaybackController`, `AttachmentPcmDecoder` and app Media3 dependencies
