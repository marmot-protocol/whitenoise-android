# Read-aloud release verification

Use this checklist alongside **TTS-001**. It covers the physical evidence required
by [background playback](https://github.com/marmot-protocol/whitenoise-android/issues/1484)
and [position verification](https://github.com/marmot-protocol/whitenoise-android/issues/2089).
Unit tests and injected callbacks supplement these checks; they do not establish
that a real speech engine, headset or screen reader works.

## Record the actual candidate and engines

Record the full source SHA, APK SHA-256, distribution/package, device model,
Android version/build and both speech engines' package/version/voice/locale.
Use a trusted CI artifact for that source. Select an installed engine through
ordinary settings. Keep the user's accounts and data intact.

One engine must actually deliver usable `onRangeStart` callbacks; the other must
actually complete speech without them. A source comment or advertised feature
is insufficient. The opt-in instrumented case
`TtsRealEnginePositionAndroidTest` accepts `ttsEngine` and `ttsExpectedRanges`
arguments and runs the selected installed engine through the production adapter.
With `ttsExpectedRanges=true`, it verifies mapped body word coordinates after
sender narration. With `ttsExpectedRanges=false`, it verifies that playback
identifies the active body sentence passage without fabricating word spans. It
leaves the default engine unchanged. Run it once with each engine, recording
actual test output. Missing arguments skip the case and cannot count as
physical proof.

## Synthetic speaker controls

For the two-member narration check, run
`TtsRealEnginePositionAndroidTest#twoMemberPlaybackSubmitsOnlyChangedSpeakerPrefixes`
with the same explicit engine/range arguments. It verifies four actual platform
submissions: A, A, B and A. It waits for all four completions and verifies that
each utterance publishes its active body sentence passage (with mapped word
coordinates when `ttsExpectedRanges=true`, or no word spans when
`ttsExpectedRanges=false`); aggregate word checks do not independently qualify
every message's word highlight.

For an unknown emoji-name pronunciation report, run the opt-in
`TtsSpeakerSynthesisDeviceTest#exportSyntheticSpeakerNameAudioControls` with
`ttsEngine` on the isolated `dev.ipf.whitenoise.android.maestrolab` pair. It keeps
ten synthetic name/punctuation audio controls and `controls.json` in a unique
`tts-speaker-*` directory under that app's external files. Record the engine
version separately. Export only those generated files and listen to the plain,
leading/trailing emoji and joined-emoji cases, comparing colon and whitespace
separators. Preserve the exact text, effective voice/locale and source/APK digest.
Successful synthesis or a valid text payload does not establish correct
pronunciation or reproduce an unknown original report. Do not record live
profiles, messages or the microphone for this test.

## Exercise the complete reader journey with both engines

Use disposable messages containing several sentences, Markdown, links,
mentions, accented text, supplementary Unicode, replies, and long collapsed
messages. Include incoming and outgoing messages from different senders.

- [ ] Start read-aloud in the visible conversation. On engines with usable range
  callbacks, words match the actual spoken body without treating the sender
  prefix as message text. On engines without range callbacks, the active
  sentence stays highlighted without fabricated word highlights.
- [ ] Pause freezes progress; Resume retains the same session and location.
  Stop and natural completion clear the highlight and controls.
- [ ] Follow reveals the current sentence beneath the player. A direct drag
  retains manual ownership across sentence changes; Resume follow reveals the
  sentence without starting paused speech. Repeat after rotation and remount.
- [ ] Select a later sentence and use Speak aloud from here. The selected
  sentence starts, with correct sender handling and highlighted coordinates.
  Repeat while paused and with a row outside the retained queue.
- [ ] Edit/delete the source, switch conversations/accounts, replace the
  session/engine, pause, seek and stop while callbacks can still arrive. Old
  callbacks never paint a different source or move the new cursor.
- [ ] Enable the installed TalkBack service through Settings. Inspect and listen
  to the transport names, progress announcements and position semantics.
  Announcements stay polite and useful without disrupting text navigation.
  Record the TalkBack version and restore its previous setting afterward.

## Background playback and recovery

- [ ] Background White Noise, open another app, lock/unlock and recreate the
  Activity during speech. The same queue continues; returning reconnects to its
  current location without replaying completed messages.
- [ ] Deliver several eligible messages in one native update while speaking,
  then while paused. Every new message joins oldest first exactly once.
  Repeated snapshots do not add duplicates. Paused arrivals wait for Resume.
  Deliver an arrival during a Previous/Next history-edge load; it waits for
  settlement and is revalidated from the native snapshot without being skipped.
- [ ] Pause/Resume/Stop from the app, notification and lock screen agree with
  one playback owner. Exercise an actual compatible headset and record it;
  simulated media keys alone do not prove headset support.
- [ ] Trigger transient and permanent audio-focus loss with another audio app.
  Both retain a resumable queue; Resume reacquires focus. Media mixing follows
  the chosen preference without taking over the other app's playback.
- [ ] Interrupt the speech engine during a multi-sentence queue. Playback pauses
  at the earliest unfinished sentence, retains later messages and releases
  focus. Explicit Resume retries; repeated failure stays paused rather than
  spinning or silently skipping ahead.
- [ ] Dismiss the notification or press Stop. Speech, focus, notification and
  service/session resources end; late callbacks do not resurrect them.
- [ ] Confirm notification and lock-screen surfaces contain only generic
  playback text, with no sender, chat or decrypted message preview.
- [ ] Remove the task from recents and exercise the configured app-lock boundary.
  Both follow the existing privacy policy and explicitly stop speech. Ordinary
  screen lock alone is not task dismissal.
- [ ] Recreate the OS process. This implementation retains no persisted speech
  queue or recovery cache: the non-sticky service starts idle. Playback never
  reconstructs decrypted text or resumes automatically after process death.
- [ ] Start a capped backlog or seek into older history, then deliver newer
  messages before the visible timeline catches up. Return to the live tail:
  arrivals are queued exactly once without another incoming message. Delete or
  edit queued text and disconnect the native feed while detached; captured
  speech is still revoked.
- [ ] Lose the native timeline feed or exceed its retention budget during pause.
  Speech stops and discards the captured queue; Resume cannot submit stale text.
  A fresh playback start reloads authoritative content.
- [ ] Switch accounts while speech is playing and while paused after an engine
  failure. The old queue is discarded before activation; notification/headset
  Resume and returning to the original account cannot revive it. A fresh start
  on the replacement account speaks only its newly selected text.

The process-owned auto-read subscription follows MDK's ordered window and pages
through a missing tail instead of jumping past unseen messages. A native gap or
subscription failure ends the session so disconnected captured text cannot be
resumed before revalidation. A fresh playback start is required. Native edits/deletions invalidate captured
speech even while the conversation screen is absent.

Live continuation retains at most the native window's 200 messages and 1,048,576
UTF-16 units across each message's authored/spoken text, using the larger length.
Exceeding either cumulative budget stops and discards the session instead of
dropping unfinished messages or growing an unattended queue indefinitely.

## Results and closure

Record each row as PASS, FAIL or NOT RUN with the candidate/engine identity and
supporting output. Repeat on the supported Android matrix identified by the
release guide. File concrete failures under their owning issue; leave missing
hardware, engine, OS or TalkBack evidence visible. Do not close the verification
issue or its tracker from unit/emulator success or a partly completed checklist.
