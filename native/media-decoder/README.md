# Selected-descriptor media decoder

The JNI library reads one read-only regular-file descriptor range. Its custom
AVIO reports the selected length, clamps reads and seeks to that range, and
refuses every secondary `io_open`. FFmpeg is built with network, protocols,
devices, hardware acceleration, encoders and muxers disabled. Media3 and Android
platform media clients are outside this library.

`lock.json` pins FFmpeg 9.0.2 and the dav1d 1.5.4 software AV1 decoder, their
source archives, and the Meson/Ninja wheels used by the build. FFmpeg's GPL,
nonfree and version-3-only components remain disabled. FFmpeg's LGPL-2.1-or-later
text and dav1d's BSD license are retained in `licenses/`. Meson and Ninja are
build tools with Apache-2.0 licenses. The corresponding upstream sources and
the build recipe remain available through the pinned URLs and this directory;
application distributors must retain the source and relinking materials required
by the included licenses.

The FFmpeg archive uses the [MacPorts mirror](https://distfiles.macports.org/ffmpeg/ffmpeg-9.0.2.tar.xz).
Its pinned size and SHA-256 match the [upstream release](https://ffmpeg.org/releases/ffmpeg-9.0.2.tar.xz).

## Process restrictions

Library loading installs an additional process-wide seccomp filter before any
selected media is opened. `PR_SET_NO_NEW_PRIVS` must succeed, then
`SECCOMP_SET_MODE_FILTER` with `SECCOMP_FILTER_FLAG_TSYNC` must return exactly
zero. A negative error or a positive unsynchronized thread ID refuses the load;
there is no thread-local fallback. Existing Android filters remain in force.
The added filter rejects fork, vfork, clone3 and exec syscalls. Legacy clone
requires `CLONE_THREAD`, `CLONE_VM` and `CLONE_SIGHAND` together, allowing native
threads while preventing a separate child process. It checks the compiled audit
architecture and rejects x32 syscall numbers on x86_64.

All four isolated media workers carry this filter. The FFmpeg workers
(`:media_av_decoder`, `:media_av_playback`) install it by loading
`libmedia_decoder.so`. The still-image (`:media_decoder`) and animation
(`:animation_decoder`) workers load `libmedia_seccomp.so` in `onBind`, before
returning the binder that delivers input. That library links no codec and
exports only `JNI_OnLoad`. Both libraries share `process_restriction.h`, so a
failed install refuses either load. The still-image app zygote must never load
either library, because the filter refuses the fork that creates each worker.

`generate_seccomp_filter.py` produces the committed `seccomp_filter.h`. The
builder requires byte identity and includes both files in cache and provenance
digests. Host tests evaluate those emitted BPF records for every supported ABI;
NDK compilation checks syscall numbers, audit identifiers and argument offsets
against its headers. Host tests do not establish kernel enforcement. API-level
and ABI-specific execution must qualify existing Java threads, new Java threads
and native threads against the loaded filter.

The bounded zero-argument diagnostic reports caller and new native-thread
seccomp/no-new-privilege state and a harmless null-argument exec denial probe. A
separate clone3 null-argument probe belongs in its own disposable test process,
because an existing Android filter may terminate that process with SIGSYS. These
diagnostics
cannot establish process death or replace the parent's watchdog, kernel PID
liveness check, capability revocation and cleanup barriers. Binder endpoint death
alone is not proof that the worker process has exited.

## Build

`python3 scripts/prepare_media_decoder.py --cache-key` prints the content key
without downloading or compiling. Repeat `--abi NAME` to select a subset;
omitting it selects arm64-v8a, armeabi-v7a, x86 and x86_64. The key includes those
ABIs, the dependency lock, both JNI sources and export maps, the shared installer
header, the seccomp header and generator,
and build script.

The source build uses a Linux x86_64 host, Python 3.12 or newer, and Android NDK
29.0.14206865 targeting API 30. Contributors and GitHub Actions use the same
recipe:

```
python3 scripts/prepare_media_decoder.py \
  --ndk "$ANDROID_HOME/ndk/29.0.14206865" --output BUILD_DIRECTORY
```

The output contains `jniLibs/ABI/libmedia_decoder.so`, `jniLibs/ABI/libmedia_seccomp.so`
and `manifest.json` with
input and output digests. Completed cache entries are checked before reuse.
Interrupted downloads and partial builds require inspection. The build uses
static libraries and hides their symbols behind the JNI export map. ARM builds
keep assembly enabled; x86 builds disable standalone assembly to avoid an
additional host assembler dependency. Both 8-bit and 16-bit dav1d paths are built.
The fixed source epoch and compiler prefix maps remove host build paths; the
embedded FFmpeg configuration retains the recipe with normalized paths.
Independent builds must still establish reproducibility for the shipped APK.

### Reusing the decoder cache on macOS

Build the decoder in a Linux x86_64 environment (for example a Docker
container running `linux/amd64`) using the same checkout and ABI selection as
your Mac build. Run `python3 scripts/prepare_media_decoder.py --cache-key` with
the same `--abi` arguments to get the cache key. Copy `manifest.json` and the
whole `jniLibs` directory from that build to
`$GRADLE_USER_HOME/caches/whitenoise/media-decoder/<cache-key>/` on your Mac.
Gradle uses `~/.gradle` by default and expects all four ABIs unless
`android.injected.build.abi` selects a subset.

Build the APK with Gradle as usual. The decoder task checks the source key,
ABI set and library hashes before packaging. If those inputs change, build a
fresh cache from the updated checkout in the Linux environment.

## JNI contract

`NativeMediaEngine` in the media sandbox package checks `Process.isIsolated()`
before loading `media_decoder`. Each process owns one session. Handles are
generated identifiers checked under a mutex; stale handles cannot address a
replacement session.

- `nativeOpen(fd, offset, length, edge, playbackColors)` accepts a read-only
  selected range up to 512 MiB and an output edge of 1 through 4096.
  The playback color option keeps the transfer of explicitly tagged SDR BT.709
  for playing frames and in-player posters. Thumbnail generation and other
  source encodings use the color-managed conversion. Stream discovery denies all
  probe decoders. Decoder contexts are created when the first read selects the
  requested tracks.
- `nativeInfo(handle)` returns square-pixel display width and height, duration
  in microseconds, display rotation in degrees, audio rate and output channel
  count. Display width includes the selected sample aspect ratio. Missing tracks
  use zero dimensions or rate/channels; unknown duration is zero. Rotation stays
  separate: the caller applies it to the returned pixels.
- `nativeRead(handle, videoBuffer, audioBuffer)` accepts direct buffers. A null
  buffer excludes that track before packet decode. The first read fixes track
  selection for the session. Each reply is `[kind, width, height, sampleRate,
  channels, ptsUs, byteCount]`: kind 1 is RGBA, kind 2 is little-endian PCM16,
  and kind 0 is EOF with the remaining fields zero. The caller supplies up to
  64 MiB for pixels and 262144 bytes for audio.
- `nativeSeek(handle, timeUs)` seeks in the common media timeline and flushes
  packet, decoder and conversion state. Returned keyframe preroll can precede
  the target. Playback drops preceding video and trims PCM by sample count.
- `nativeClose(handle)` releases the session; closing a stale handle is harmless.

The timeline uses one `format.start_time` origin for both tracks, retaining their
relative offset. Negative preroll down to ten seconds is preserved. Timestamps
outside that lower bound or beyond 24 hours are refused. FFmpeg's default
decoder handling of skip-sample metadata remains enabled.

## Resource and compatibility limits

Source dimensions retain the 32768-edge and 200-million-pixel admission bounds.
A requested video decoder additionally caps its surface at 16777216 pixels
before allocation. Oversized decode surfaces produce a resource refusal instead
of a smaller hidden decode. Explicit playback reads give video decoders frame
and slice threads, one per online core up to four. Automatic posters, probes
and waveforms, and every audio decoder, stay single-threaded; dav1d frame delay
stays at one. The threads live in the same worker under its seccomp
filter, and each holds its own decode context, so peak worker memory grows with
the thread count. The 64 MiB per-allocation ceiling applies to FFmpeg's allocation API.
This is not a process-wide or aggregate native-memory limit: dav1d internal
allocations and runtime overhead are separate, and reference frames can
consume more in aggregate.

Playback lookahead retains at most 8 MiB of compressed packets. Optional PCM
uses queued audio and lets the video decoder consume queued packets into at most
12 retained native frames with a 40 MiB byte cap. This queue holds references to
decoded buffers. It probes the demuxer only after the compressed queue drains
and yields on pressure or after 40 ms of optional work at a codec boundary.
Playback consumes the frames in order and seek clears the queue. Each track can
also hold one pending decoded frame, and a video seek can keep one additional
preroll frame until the target's coverage is known. The packet cap is 512,
scaled by the video thread count (up to 2048)
while a frame-threaded video read holds interleaved audio packets. A read selects the earlier timestamp
after both active tracks have a frame or have ended. Outputs use backpressure
through the caller's buffers. The decoder drains both tracks at EOF and resets
their state on seek. Unsupported codecs, changed audio formats, malformed inputs
and exhausted work budgets raise bounded `IOException` reasons.

Selected audio accepts 8 through 96 kHz and up to eight input channels, then
produces one or two PCM channels at the source rate.

## Display geometry and color

Video geometry validates the declared container sample aspect ratio before
FFmpeg can normalize it. Only the canonical unknown ratio, 0:1, selects frame
or codec-parameter metadata instead. The selected raw ratio must be positive or
canonically unknown; malformed declarations produce a typed refusal. A ratio
that remains unknown is treated as 1:1. The reported display width rounds coded
width times the selected ratio. Both display dimensions remain subject to the existing
32768-edge and 200-million-pixel metadata bounds. Invalid or extreme display
geometry produces a typed refusal. Scalar metadata validates every reported
track before read-time selection, so malformed video aspect metadata can also
refuse audio-only extraction from a mixed file; it never substitutes coded
geometry to hide that refusal.

Returned RGBA pixels bake that display aspect into square pixels and preserve
the complete field of view. The requested edge is an upper bound. Conversion
textures additionally fit within 8388608 pixels and the 64 MiB allocation
ceiling, including worst-case 64-pixel internal width alignment, 32-row alignment and padding for
internal RGBA64 color conversion. Common 3840-by-2160 textures remain full
size when the requested edge allows them. Larger textures reduce proportionally;
metadata retains the original display geometry. Rotation remains a separate
scalar throughout.

Fresh dynamic libswscale contexts use its stable backend, the same bounded thread count and explicit
perceptual intent. When dimensions change, the first context resizes in the
source pixel encoding with its color properties and HDR side data retained.
Only then does the second context map that bounded image into full-range RGBA
with BT.709 primaries and the sRGB transfer function. Its destination carries
no source HDR mastering metadata. A playing frame or in-player poster with
explicit limited-range 8-bit BT.709 encoding and no HDR or ICC side data
retains its source transfer. Aligned native frame buffers keep conversion
padding private; only packed RGBA row bytes enter the shared output.

Unsupported matrix or transfer metadata is refused. HDR inputs require explicit
matrix, primaries and transfer metadata. Compatible Dolby Vision profile-8 PQ
or HLG base layers require their matching compatibility identifier and explicit
BT.2020 non-constant-luminance encoding; enhancement-layer and RPU rendering
are outside this path. Profile 5, IPT matrices and unsupported configurations
produce typed refusals. These source contracts and host arithmetic fixtures do
not establish tone-map appearance, format fidelity or device performance;
reference images and exact-APK execution must qualify those results.

Each call has a 1500 ms cooperative interrupt deadline and a finite packet-work
limit. Native codec work can ignore cooperative interruption. The owning isolated
service must retain its independent hard watchdog, callback revocation and exact
process-death barrier. `nativeClose` cannot interrupt a call holding the JNI
mutex. Host fixture tests validate build guards and recipes; Android compilation,
format fidelity, seek, lifecycle and resource recovery require exact-APK CI tests.

### Replaying scratch frames and RGBA conversion on the host

From the app repository, run the same replay as Android CI:

```sh
python3 scripts/test_media_video_scratch.py
```

The script verifies the archive against the decoder lock and builds host
`libswscale.a` and `libavutil.a`. Pass a configured, built tree from the same
FFmpeg pin as a positional argument to reuse it.

The replay compiles the decoder's scratch helpers, conversion statements and
conversion cleanup under AddressSanitizer, with LeakSanitizer on Linux. It
supplies the fitted dimensions and output buffer that JNI provides on Android.
It checks scratch reuse, side-data reset, replacement of a shared buffer,
resolution and pixel-format changes, and teardown. It also converts saturated
limited-range BT.709 red at source size and after a 2x downscale, and compares
every pixel with the pinned FFmpeg output for the sRGB, retained BT.709 and
light-level cases. It checks the RGBA colour fields, that no side data reaches
the RGBA frame, that the scaled scratch keeps the source format and colour
properties at the target size, and that an odd width fills an exact
`width * height * 4` buffer. The Android emulator suite covers actual video
decoding and playback.
