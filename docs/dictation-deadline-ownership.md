# Dictation deadline ownership

The deadline owner implements one tranche of [issue #3251](https://github.com/marmot-protocol/whitenoise-android/issues/3251).
The capture and completion owners extracted by earlier changes remain the production boundaries.

## Responsibilities and lifetimes

| Responsibility | Authority | Lifetime |
| --- | --- | --- |
| Original account/chat and explicit completion intent | Controller, immutable target and completion owner | Logical dictation session |
| Recorder and retained audio | Platform capture owner and caller-audio buffer | Capture through recovery or discard |
| Provider identity and callback fencing | Generation owner | One recognizer generation |
| Accepted chunks and recognition retries | Recognition coordinator and restart owner | Logical session, with per-chunk retry state |
| Draft validation and send dispatch | Existing completion subowners | Completion through known transport outcome |
| Recognition deadlines | Recognition deadlines owner | Session bound plus one generation bound |

The controller supplies identity predicates and timeout diagnostics. The deadline owner holds
cancellation handles and decides whether a generation-processing bound applies during audio drain.
Generation readiness and retirement cancel only the generation bound.

## Correctness rule

An accepted completion with queued caller audio starts a drain attempt. Its deadline is
90 seconds or, if longer, 30 seconds plus five times the length of the waiting audio, up to
330 seconds. It counts all audio still waiting, up to 60 seconds of it, even for a speech
service that gets shorter pieces per request. The deadline is a ceiling, and each recognized
piece renews it. The attempt cancels an existing generation-processing timer and suppresses
replacement processing timers until it ends.
Provider startup has a 30-second readiness bound when White Noise records (for model load)
and a 10-second readiness bound when the provider records itself. The 30-second bound does
not end a request when the speech service is already reading the audio or has returned
words; that request gets the 390-second answer bound instead. The 20-second processing bound
applies only to provider-owned recording. While White Noise keeps recording, a request that
started but does not answer ends when the 390-second answer bound runs out, and it counts as a
timeout. The 390 seconds start when the speech service reports ready. If the service reads the
audio but never reports ready, they start at the end of the 30-second startup wait. So such a
request ends after at most 420 seconds. Target validation and transport dispatch keep their
existing independent limits.

A retryable provider failure during recording (network, disconnect, busy, no answer in time, or
unknown server error) does not end the recording. The microphone keeps recording, audio stays
queued, and White Noise repeats the request after 0.5, 1, 2, 4, 8, 15, and 30 seconds. After a
timeout (including a started request that does not answer within 390 seconds), White Noise
repeats the request at most twice. After those seven attempts or the third timeout, the
recording ends visibly with all audio kept for Retry. Any accepted answer resets the count.
During a second hearing while the microphone remains open, each piece has three attempts.
A blank reply (even if the provider has unread PCM), temporary provider error, or watchdog
expiry uses one attempt. Exhausting that budget normally ends the recording visibly and keeps
recognized words and unresolved audio for Retry, including after three unread blanks. After
Send, three unread blanks leave the draft and unresolved audio for Retry. When a live piece
exhausts that budget with fully read blanks (the provider read the whole request), recording
can continue if White Noise fills the piece from the first hearing, releases it as quiet, or
defers to that first hearing. See [dictation-lifecycle.md](dictation-lifecycle.md) for
details.
The short reconnect wait for the previous recognizer to finish still applies.

The drain deadline survives ready callbacks and replacement recognizers, and resets each time a
chunk is recognized. Repeating the same drain request leaves its deadline unchanged, so a
provider that makes no progress still ends within that limit with the recognized text and audio
kept. Terminal cleanup releases it; an explicit Retry starts a fresh bounded attempt. Once all
audio has settled, the drain timer is retired before completion validation or dispatch begins.
Those operations retain their own bounds. Successful completion uses the captured Paste or Send
intent and the original draft revision checks. Timeout or exhausted recognition retries retain
the recognized prefix and unresolved audio for recovery. Late callbacks remain fenced by the
existing session and generation authorities.

## Verification and remaining work

`ConversationDictationRecognitionDeadlinesTest` covers timer ownership and replacement.
`ConversationDictationControllerTest` covers slow completion across generations, backgrounding,
recovery and the original total drain bound. `ConversationDictationDeadlineCoverageTest` keeps
production timer creation behind the shared policy. Manual scenario DIC-010 covers physical usage.

Issue #3251 stays open for its remaining behavior and device qualification. Provider decoding
performance needs separate profiling; the deadline fix changes how long completion is allowed to
wait. Cross-screen control design remains in issue #3073.
