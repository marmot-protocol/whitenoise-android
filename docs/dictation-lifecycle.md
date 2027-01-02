# Dictation completion and foreground ownership

Android owns capture, editor presentation and foreground-service lifecycle;
MDK continues to own draft persistence, target validation and message dispatch.

`NotificationStreamForegroundService` is the sole Android foreground service
for connection work and app-owned dictation. `ConversationForegroundRecord` owns its independent leases and ordered posts.
Its dictation delegate renders
only the controller's current, opaque session token. Connection and microphone
work hold independent leases; releasing one keeps the other alive. The host
publishes the union of their actual foreground-service types. Boot/sticky
connection recovery never acquires a microphone lease. Connection Stop reads
ownership on Main, leaves a queued microphone start alone, and is fenced by
newer connection requests; an old User toggle cannot bootstrap after it was
disabled while the host was still being created.

The dictation card has ID 1003 and its own channel; the connection card keeps
ID 1001. Active capture and final transcription
show dictation controls; failed recovery shows Open app, Retry and Discard. After successful
completion, dismissal or recovery expiry, it shows the ordinary connection card,
or is removed if no foreground work remains. Every promotion and removal uses
this same service record on Android's main thread. Connection refreshes do not
retain a separate copy of dictation controls, and no restoration callback can
re-publish an old session after completion. This matters because Android queues
foreground notification posts and retains the submitted notification in the
service record. See [ServiceRecord](https://android.googlesource.com/platform/frameworks/base/+/master/services/core/java/com/android/server/am/ServiceRecord.java)
and [foreground-service types](https://developer.android.com/develop/background-work/services/fgs/launch).

`ConversationDictationCompletionIntent` distinguishes an automatic endpoint
choice from an explicit gesture and a committed delivery. Silence seals capture
and selects the configured default. Until delivery commits, the first explicit
Paste or Send overrides that default. A committed Send can still be replaced by
Paste or Cancel until its handover, described below. The controller owns the capture lease and facade; the recognition coordinator
owns generation fences, replay provenance, transcript spans and bounded retries.
The completion owner owns validation, conditional draft writes and one dispatch claim.
The foreground card and in-app controls read that
same state; `ConversationDictationNotification` renders the drawer controls
without owning lifecycle or recognition.

Paste writes the transcript to the draft. Send follows the existing immutable
origin payload, reply, account, target and semantic draft-generation fences.

A Send has two steps inside its one dispatch claim. Reserving sets the captured
draft aside and stays reversible through translation, recipient lookup, earlier
sends and the group lock. The handover is the point of no return: adding the
pending message when the chat is open, or the first MDK send call when it is not.
Handover and take-back compete for the claim on the main thread. When Paste or
Cancel wins, no MDK send call is made, the captured draft returns, a pending agent
model choice stays unused, and Paste inserts the original transcript rather than a
partial translation. When the handover wins, every control closes and stays closed
through retries. Text typed in the meantime is kept beside the returned draft.

Send translates through the open composer while the app is in front. Android keeps
that composer when another app opens, but it may not translate there, so a Send from
the card translates without it. The composer's language choice still counts: a
changed or switched-off translation sends nothing. App Lock, a restarted engine and
a signed-out account end the permission to translate in every case. A send that is
refused while the app is not in front, or that App Lock turns into Paste, also posts
a silent notification, because the card is gone by then. It says that nothing was
sent and which chat to look in, without naming the words, the chat or the account.
Transcription may still run or fail at that point, so it promises the dictation and
not its text. The next dictation removes it.

A pre-transport rejection becomes `SendBlocked`, retaining the transcript and
original draft separately. Retry explicitly submits the retained transcript
against the unchanged origin without recording again. If the composer has changed,
an explicit Paste recovers the transcript into the latest draft for review; Retry
cannot absorb another writer’s text or attachment generation. A dispatch
whose acceptance is uncertain remains `DeliveryUnknown` and offers no resend.
Send never reports success by silently performing Paste. An incomplete recognition
retains its unresolved audio for Retry and recovers known text into the origin draft;
it cannot automatically submit that prefix. Provider settings remain accessible.
An involuntary abort while recognition is still active retains this incomplete
status. Completed text awaiting validation is not described as interrupted speech.

Tests exercise captured asynchronous notification posts/removals across both
startup orders and all three actions, independent lease removal, microphone
promotion rejection, explicit choices during automatic final-drain processing,
blocked Send/retry and uncertain transport. Physical qualification additionally
checks the actual drawer/service records and provider on the exact PR artifact.
The permanent manual matrix is DIC-002 in
[manual-release-testing.md](manual-release-testing.md).

A rejected dispatch may advance only its draft revision after its own conditional
rollback succeeds. The draft adapter returns the generation accepted by that
write, rather than sampling the latest generation afterward. Retry Send keeps
that exact fence, so even a concurrent same-text attachment mutation blocks it.
The account, conversation, reply and captured text remain the original payload.

Capture, processing and recovery are separate phases of one logical foreground
lease. The microphone type is removed only after native recorder closure is
acknowledged. Only then can a waiting recording or a Send running alongside
it take the slot. It reuses the foreground service registration only if the
service is active and has confirmed readiness. If the service never confirmed
startup or rejected it, the next recording or returning Send requests a new registration.

A failed transcription retains its bounded volatile PCM and text
under non-microphone `specialUse` protection for up to 30 minutes, showing
“Dictation needs attention” with Open app, Retry and Discard. Retry and Discard
need an unlocked device. Recovery never leaves recording
Cancel/Paste/Send controls behind. Discard, successful delivery or Paste recovery
after all audio is resolved ends that lease and wipes remaining PCM. Expiry ends the
lease and leaves one ordinary dismissible notice, but the recording stays offered in
its chat while the process lives. The recovery deadline uses elapsed time, including
deep sleep. Timer delivery, foreground return, native closure and recovery actions
check that deadline before reattaching or accessing retained data. Cleanup runs
when a callback executes; no wake lock or exact-alarm permission is added.
The deadline bounds foreground protection. Notification expiry runs on the next
callback after wake.
Fresh caller-owned chunks contain at most 15 seconds of PCM. A rejected nonzero
chunk can be retried with its immediately preceding recognized span when the
whole request fits the 30-second provider limit. The provider's positive full
result replaces that span, including corrections or punctuation changes; a
blank result or NoMatch does not resolve any of the rejected samples. An exactly
unchanged positive replay that settles its new audio retains the earlier context,
with its noncontiguous sample provenance kept explicit.
Recognized context counts toward the 10-minute volatile PCM limit, but is not unresolved audio. If context does not fit, is unavailable, or cannot be decoded,
Retry retains every unresolved sample and does not open a new microphone. A
foreground return after Android destroyed the service
can reattach recovery; a rejected reattach preserves the existing failure/data. Every native closure acknowledgment uses the same logical-session fence. Returning before closure defers recovery reattachment and leaves the watchdog armed; leaving the foreground cancels that deferred request.

While an authorized microphone type is active, connection wakes, registration
sync, toggles and presentation refreshes update the notification without calling
`startForeground` with microphone again. Ordinary type bits may conservatively
remain on the existing record until capture closes. A rejected narrowing keeps
that record protected, replaces its obsolete presentation and retries narrowing
on a foreground return. It never detaches and restarts from background, or
changes the user's Keep connected preference.

A connection first enabled during dictation shares its already authorized
`specialUse` protection. It retains that legitimate type for the connection lease,
including after dictation completes, rather than adding `remoteMessaging` from a
background wake. A later lease created without dictation derives its type from
the initiating trigger as usual.

Android 14 and later allow an unlocked user to swipe away an ongoing notification.
There is deliberately no delete/cancel callback: hiding presentation must not
stop capture, lose the completion intent or change Send to Paste. In-app controls
remain authoritative, and a later phase may update the card. This differs from
Android's foreground-service Task Manager Stop action, which stops the process
without callbacks. See [Android 14 notification dismissal](https://developer.android.com/about/versions/14/behavior-changes-all#non-dismissable-notifications)
and [Task Manager Stop](https://developer.android.com/develop/background-work/services/fgs/handle-user-stopping).

The origin chat shows the same recording above its composer, with the reason,
Retry and Discard. That notice is not modal, so typing, attachments and Send stay
usable, and it needs no notification permission. An answered call, lost audio
focus and a recorder failure end in the same place as unrecognized speech: known
words are already in the draft and the recording waits. Pause other audio holds
exclusive audio focus while a dictation records inside White Noise. Android then
plays no notification sounds, unless the maker of the phone decided otherwise. A
ringtone depends on the version: late Android 15 and 16 keep it silent and the
dictation goes on, while earlier versions and 17 ring aloud, take the focus and so
end the dictation at the first ring. With the setting off no focus is requested, and
only White Noise read-aloud and voice messages pause and resume, as they do with it on.
When the chosen provider cannot use audio from White Noise and records on its own
screen, the setting has no effect: White Noise asks for no focus and pauses nothing,
not even its own speech, and that provider and the phone decide what is heard. When the
app is in front
but another part of it is open, one top notice says that a recording waits in its
original chat. When the app is not in front, that is said on the next return, once
for every recording that still waits. The shell reports the screen the person lands
on, and until it has settled there nothing is said: not behind App Lock, not while a
notification, a link or an account switch still changes the screen. Landing in the
chat that shows the recording needs no notice. The composer of that chat reports a
recording as seen once the card with its own Retry and Discard has been drawn in front
of the person for a second. A shorter look does not count, and leaving starts the
second again, so whoever only passes through still gets the notice in the next place.
With a screen reader it takes ten seconds, because the card is read after the name of
the chat, and a longer reading time from the system settings counts for everyone.

Only the card of exactly that recording counts. A new dictation in the same chat, a
Retry that runs, the controls of words that are not saved yet, a voice note and the
card of a newer recording take its place, so they keep its notice for the next screen.
So does a search, chat info, a new group or another page that replaces the composer.
A composer that still fades in does not count either, nor does a window that is too
short to show the card with both buttons. While another window has the focus, such as a
profile, a chat picker, a sheet or a dialog, nothing is said, because a notice
underneath would be over before that window closes. The same goes for a message menu or
a sheet that leaves the focus and the keyboard where they are. Whoever is in doubt
about a look gets one notice too many, never one too few.

The notice comes before the recording is set aside for a dictation
that is already queued, so a queue does not swallow it.

A new dictation never destroys a waiting recording. It sets the recording aside
under its own chat, records at once and offers the older recording again
afterwards. At most four recordings wait at a time. When there is no room, or a
recording cannot be set aside because its text is not saved yet, the new dictation
is refused and the waiting one is shown. Retry on a recording that was set aside
runs before dictations that are queued. Only a finished Retry, Discard, or the end
of its account or chat removes a recording from a running app. Recordings that were set aside hold no
foreground lease, so Android may still end the process and lose them.

The end of a chat removes its audio at once, whether the recording waits, is being
retried, is queued or was set aside. Words that are already in the draft go with the
chat. Words that never reached a draft are the only copy left, so they outlive the
chat as text without audio. The same goes for a Send that finds that the person is no
longer in the chat. The controls then say “Dictation not saved” and offer Show text
and Discard. Show text opens the words to read and copy. Retry, Paste and Send are
gone, and nothing else writes, sends or records for that chat: no return to the app,
no unlock, no button on a card and no late answer. Until the words are discarded a
new dictation is refused, and a notice says why.

App Lock never destroys a recording. When the lock screen appears during a
dictation that still records or that silence completed, the dictation ends as an
answered call ends it: the microphone closes, nothing is sent, and the recording
waits with Retry. A Paste or Send that was tapped before the lock is still
transcribed. A Send leaves only if it had already set the captured draft aside,
otherwise it is not sent and its words wait like those of Paste. A dictation that
waits its turn is sealed and kept, and a failed one is left alone. While the app is
locked, no draft is written: recognized words wait in the process and reach the
draft after the unlock, also those of a Retry tapped on the card. A Retry never
sends. The card and the notices show the same generic text as always.

A voice note that records keeps its own card and its microphone type in the shared
foreground service. A dictation recording that waits underneath gets its card back
when the voice note ends.

A split passage with ambiguous changes, such as a faint television during a pause, can
stop capture after three fully read blank replies. The recognized words and audio stay
available for Retry. Later speech requires recording again.

While the microphone is open, a chunk that never reached the level the app counts as
speech can be released once the provider has finished it without a word. When that chunk
may contain speech, the rules for a second hearing below apply. When the words before
it are still at hand, it is first heard once more together with them. When the
buffer is full, White Noise leaves out only digital silence (samples that are all
zero). Any other sound, even a quiet one, may be speech, so dictation ends visibly at
that point and keeps its captured audio. Recorded audio that reaches the level White
Noise counts as speech is kept until it has a result. There is only one exception:
when a request is heard once more in pieces, White Noise can delete a single piece
that gave no words, under the rules described further below. After Paste, Send or
automatic completion, the rule is stricter because the last part may be a quiet word.
A chunk is then released only if it is also at least ten times quieter than the voice
in the same recording. The comparison uses the chunk's loudest sample and the voice
reference established by earlier audio from the same recording. This covers the
pause before tapping the button and a long pause between two waiting chunks. If no
audio in the recording with voice in it has produced words yet, nothing is released.
The 65-minute limit of one dictation still applies.

While recording with White Noise's own microphone, capture continues when the speech
service falls behind or hits a retryable failure (network, disconnect, busy, no answer
in time, or unknown server error). Audio stays queued while the request is repeated
after 0.5, 1, 2, 4, 8, 15, and 30 seconds. A started request that does not answer ends
after 390 seconds and counts as a timeout. A speech service that stops reading its audio
for 30 seconds during a recording also counts as a timeout, even if the service then
closes its end of the audio pipe. After a timeout, the request is repeated at most
twice. Any accepted answer resets the count, and after those seven attempts or the third
timeout, the recording ends visibly with all audio kept for Retry. A retryable provider
error counts toward a split piece's three-attempt limit while the microphone remains open
as well as after finish. Retry over sealed audio can proceed after a microphone mute
reported while an already failed recording was closing.

White Noise retries a server error even before the first text, because a cold or
restarting speech service may report one. A problem that only the user can solve ends
the recording at once: a missing or replaced speech service, a language that the service
does not support, or a missing speech model that the service names. Paste and Send stay
available in the composer and in the notification during waits between attempts.
Choosing either starts the next attempt at once. A speech service that is already
reading the audio may report readiness late. In that case, the 30-second start limit
does not end the request, and the 390-second answer limit applies. Neither a late
readiness report nor an end-of-speech report without a result restarts or shortens the
390-second limit. "Reading the audio" means the service has taken more than 128 KB
(about four seconds) from the pipe, since the pipe itself holds the first part. The
verified offline speech service receives audio only after it reports readiness, so the
30-second start limit always applies to that service.

Memory for the 10-minute volatile buffer is taken as audio arrives rather than up front,
bounded by a pool shared across all recordings in the process. In that pool, every
recording is guaranteed 90 seconds, and the rest is borrowed. Reaching the limit still
ends the recording visibly and keeps all audio for Retry. Borrowed audio also needs free
app memory. If growing the buffer would leave less than 7.68 MB of the app's heap free,
the recording ends the same way as at the limit. A read that completes a one-minute
segment needs 1.92 MB of free heap for the copy of that segment, in addition to the 7.68
MB. This check never applies to the first 90 seconds. If memory is short when a
recording closes, its last segment stays in the buffer. While a request for the audio is
open, White Noise repeats the copy about every 50 milliseconds, and the request
completes once memory is free. After 20 refused repetitions, the request fails and
counts as a failed attempt, and the audio is kept for the next request, for example on
Retry. For services that receive short pieces of audio instead of one-minute segments, a
pause in speech can close a piece after any read. Every read for those services includes
the copy of its piece in the free-heap check. If a copy still fails at any point in a
recording, the recording ends visibly as it does at the limit and keeps all audio stored
so far. If a copy fails while audio is sent to the speech service, the audio stays in
the buffer and the request is repeated. When White Noise records audio itself and its
own microphone fails, dictation never falls back to the speech service's microphone; it
fails visibly as "microphone in use". White Noise records audio itself for a speech
service known to read app audio, and for one whose support for app audio is not yet
known unless that service can record for itself. A speech service can record for itself
if it is the one selected in Android settings or is preinstalled. Such a service uses
its own microphone unless it is known to read app audio.

During a second hearing after capture, if White Noise learns that the reply or edit
target was deleted, it stops further requests and keeps recognized words and the
remaining audio. Retry recognizes that audio and writes into the chat draft. Retry in the
composer works for the current recording and for one that was set aside. When a queued
recording's reply target is gone, White Noise recognizes it into the chat draft. If the
user chose Send for it, White Noise sends nothing, and the words wait in the chat draft
with a notice. The same happens when the chat's composer shows another reply by the time
the recording gets its turn, even if it is still running then. It also happens when the
composer shows another reply at the moment the chat closes. When White Noise learns you
are no longer in the chat, it discards the audio and preserves unsaved words as text
you can read, copy or discard. After the recording ends, White Noise checks
chat membership for a deleted reply before saving recovered words to the draft if a
split request fails or a completed split still holds audio for Retry. This includes a
timeout or exhausted retries during a split request, and a later request that ends with
words or silence, times out, or runs out of retries before White Noise lines up the held
piece again. The same check runs before saving provisional words from an unfinished
split piece, offering Retry when the split holds audio without accepted words, or
recovering a fully processed final split piece after leaving the chat. If the check or
a chat update confirms removal, unsaved words from an early provider response also stay
available as recovery text. For the current recovery session, White Noise remembers a
reply deletion it already knew about when the chat closed.

Fresh Retry of an empty failure checks the mounted reply selection through provider
startup even after the deleted reply was cleared. Selecting another reply during pending
provider readiness keeps Retry available and prevents launch for a stale target.

If another person deletes the replied-to message while that chat is open and a dictation
runs, the recording and Paste continue. White Noise refuses Send because the reply would
point to a message that is gone; instead, the words stay in the draft with the existing
notice. White Noise checks once more after preparing the attachments for that Send. If
the open chat still has a record of the deletion at that moment, the same applies, and
the attachments stay in the composer as well. Otherwise, Send goes out as that reply,
like a typed reply, which has no such check. When the chat is not open, White Noise does
not know about the deletion, and Send still goes out as that reply.

During dictation into the edit of a sent message, if the user cancels, saves, or replaces
the edit while still recording, White Noise discards the recording. If the user ends the
edit after choosing Paste, or after dictation has failed, White Noise keeps the remaining
audio and unsaved words. Retry writes them into the chat draft, never into another edit.
The same holds for a running recording when the edit ends without the user ending it, for
example because the conversation closes. White Noise keeps queued recordings for that edit
in the same way, except one that is still recording when the user ends the edit. If the
edit ends without the user ending it while a queued recording for that edit is still open,
the recording stops there, and its words go into the chat draft even if the recording is
set to send automatically after silence. White Noise never sends these words
automatically.

The edited message can also be deleted or expire while its edit is still open in the
chat. That edit can no longer be saved, so White Noise does not write into it anymore.
Capture continues if the editor stays open. If timeline deletion closes the editor,
capture stops, the app keeps the dictated words and remaining audio for Retry, and
typed edit text is copied to the draft when the editor can preserve it there.
When the dictation finishes, its words go into the chat draft. When it fails, the words
recognized so far go into the chat draft at once, before Retry. If a recording has
already been set aside, its recognized words go into the chat draft when the edit closes
or when the user discards its audio, whichever comes first. The same holds for a failed
recording that was not set aside: discarding its audio never discards its recognized
words. Audio that is not yet recognized waits for Retry, which also writes into the chat
draft. White Noise never sends these words automatically. If the message is no longer
loaded in the open chat, its deletion is not known, and the words still go into the
edit.

When the recorder for a queued recording stops on its own, at the limit or because it
loses the microphone, that recording finishes at once: the controls stop showing it as
recording, and another chat can start a recording. When the stopped recording gets its
turn, its audio is recognized without a Retry unless Android silenced the microphone.
A queued recording that Android silences shows the microphone-in-use message when it gets
its turn and keeps the audio for Retry, even if Paste or Send was already chosen.
For other recorder endings, the same automatic recognition applies when the recorder stops
on its own after the recording gets its turn, including while Android is still starting
the foreground service. Recognition then begins as soon as that service is ready. For a
recording that never waited in the queue, if its recorder stops on its own while the
user is still speaking into it, dictation stops visibly and keeps the audio for Retry.
After Paste, Send, or automatic finish, the remaining audio from these other recorder endings
is recognized without a Retry. When the recorder stops on its own in any of these cases, the end of
the message may be missing, so Send does not send it, even after a Retry: the words wait
in the chat draft. A recording that is set aside keeps only captured audio without a
result. White Noise wipes recognized audio that served as context for the next request.

When the phone's speech recognition app receives live audio, dictation sends it
recorded audio in requests of up to 60 seconds and deletes that audio after an
accepted result. Before accepting a result, White Noise compares the number of letters
with the seconds of voice in the audio. Voice is measured against the room noise of
the same recording. The text counts as too short when the audio has at least 8 seconds
of voice and produces fewer than 9 letters per second of voice. Chinese, Japanese and
Korean characters count for more.

In long live-audio mode, White Noise can give a request of at least 12 seconds a
second hearing in pieces of about 20 seconds when the first result is short or blank.
Each cut needs a window of about three tenths of a second close to the
request-wide background estimate. When no window fits that estimate, audio of
that length close to a nearby background estimate counts as a possible pause
only when local speech reaches the required ratio above it. If any cut lacks a
qualifying window, White Noise keeps the first transcript when it has words.
A request with at least 8 seconds of measured voice and a blank result retries
the same audio boundaries when it cannot be split or when the five-minute cap
has elapsed. After three fully read blanks, a whole request below the speech-peak
threshold can be released while the microphone is open if the levels stay steady on
both sides of one background-level change. That change can go up or down and can
fall inside an audio measurement frame. An ambiguous whole request stays available
for Retry. A speech app's own report that a result is incomplete does not start a
second hearing. Steady noise at one level does not cause a second hearing. Whether it
is let go then follows the ordinary rules for silence described above. The same audio
is split at most once. Loud, varying background sound during a pause can count as
voice and trigger a second hearing even if the first transcript captured all the
words. If the second hearing cannot resolve that sound, the recognized text stays in
the draft, the audio stays for Retry, and the chat receives no message.

When a cut relies on the nearby background estimate, the final draft keeps words
from both hearings to guard against cutting through soft speech and deleting real repetitions.
Filling a gap also keeps unique words from the other pieces. It takes at least two
matching words to join the readings at a gap, so a word can still end one sentence
and start the next. The readings can contain
different written forms of the same words, such as "11" and "eleven".
Without reliable timing both can appear. For other cuts, the transcript with more letters
stays, either the first one or the one from the pieces. The request-wide background
estimate can include quiet speech. A cut using that estimate can lose a first-pass word
if the longer replacement omits it.
A blank result covers the request only after the app writes all its PCM and has proof that
the pipe drained, either from the feeder's earlier drain observation or from a zero unread
count at the callback. That proof is sufficient before EOF. The feeder still gives
EOF-driven providers the existing 30-second stall window to consume the remaining bytes
before closing for EOF. Without that evidence,
quiet or varying audio stays available for Retry. A final chunk containing only zero samples
can still settle locally. Once the recorder seals capture, a racing blank uses the ended
room-level rules even before the interruption callback reaches the controller.

A piece with no recognized words can be released early as steady noise if it passes both an RMS
check and a separate individual peak check. The RMS of the full 100 ms windows and the
25 ms windows, including the final short window, must stay below 1.5 times the room
level, defined as the 20th-percentile RMS of full 100 ms frames. The peak check includes
every sample and requires every sample peak to stay below twice the median peak of quiet
full 100 ms frames (those with RMS at or below the room level). A brief peak reaching
that limit can keep the piece for retry. Because a longer piece has more opportunities
for an intermittent noise sample, the peak limit has more margin. Comparing RMS with RMS
and peaks with peaks lets ordinary steady fan noise settle right away while recording is open.
After Paste, Send, Retry, or automatic finish, an unfilled split piece whose fully read blank
attempts are exhausted needs steady noise at one level or a detected steady background-level
change before it can be released. Its peak must also be below 2% of full scale and at least ten
times below the recognized voice. A nonfinal steady
piece failing this room-noise check after three fully read blank attempts keeps its exact audio
while the app recognizes the request's remaining pieces. Once the last piece settles, earlier
steady pieces use the recognized voice for the same check. The app holds unresolved audio while
processing later captured requests, returning it for explicit Retry after attempting ready
audio. Retry inserts recovered words in their original positions, including words retained only
from initial recognition. A final steady piece that still fails the room-noise check after
three fully read blank attempts keeps its audio for Retry, even when first-pass words align to
that piece. Existing words stay in the draft. Sending still requires a new tap.
Any other piece that gives no words is tried up to three times within its own limits,
so the pieces are never joined back into the
long request. A piece with even one short word counts as spoken. A result with only
punctuation counts as no words for a piece and for a request with at least 8 seconds of
voice. For that 8-second check, each replay part derives a voice threshold from its own room
level, measured in 100 ms RMS frames. If another part is quieter, the check can lower that
threshold to 2% of full scale, measured in RMS. Quieter frames use their own part's threshold.
Sustained ambient sound above the threshold can keep audio for Retry. Sound below the measured
threshold can still settle with punctuation alone. Punctuation alone also counts as no words when
it would replace words already recognized from the same audio (the replay of a pause together
with the words before it). When the
recognizer replays older words along with new audio, a repeat with identical normalized
words keeps the established voice reference even if capitalization or punctuation
changes. A replay judged to be a correction also keeps that reference, even if the new
audio includes a loud sound. Pure changes in word spacing ("bookshop" becoming "book shop") count as
corrections. The comparison recognizes added words after a word join, including when
the word count stays the same. A change that expands words and changes spelling can
look like added speech, for example "I'll" becoming "I will." A fresh result with words
or a replay the comparison judges to add words updates the voice reference.
For one through six above-threshold 100 ms frames, dictation checks which 25 ms windows
also pass the RMS threshold. Each stretch of four consecutive qualifying windows uses
their lowest PCM peak, so the voice reference and the later room-noise check both use
peaks. Dictation takes the highest such value within a run and the lowest across separate
runs. This keeps a sustained isolated knock from masking distinct quieter speech and
keeps a brief click from setting the reference. A short recognized word can establish
or lower a reference. For seven or more qualifying frames, dictation uses the lower
median of per-frame PCM peaks after excluding the two loudest. An absent estimate has
a level of zero.

After capture ends, a replay judged to repeat or revise earlier words without adding new
ones keeps the new recording and earlier text for Retry when 100 ms of consecutive 25 ms
windows stay above the room-noise limit derived from earlier recognized voice in the
same recording. A brief click can still let the replay settle. A correction can appear
in the final text when the replay settles.

When a fully fed replay leaves audio unheard, Retry sends the unresolved chunk on its
own and can include contiguous following audio within the normal request limit.
A subsequent no-word outcome cannot reattach the same rejected full-word replay to that
chunk. Where the provider uses leading acoustic context, the previous span still
supplies it. Earlier words stay in the draft. When the first hearing lacks words from a
recovered piece, the recovered words stay at the original audio position, preserving a
repeated phrase across a boundary. A Retry on its own that returns no words after three
attempts, including blanks with unread PCM, keeps the audio available for the next Retry.
Discard drops that audio and leaves the recognized words in the draft. After a failed
Send, sending the recovered draft requires a new Send tap. A short, fully fed
punctuation-only answer can be inserted and can gain a symbol from the next replay.
Result text and punctuation-only replies can settle a fully fed request without proof
that every byte was read. Quiet release and blank-based transcript coverage require
the provider to read the whole request. Punctuation alone cannot set or replace
the voice level used for room-noise decisions. A split piece's blank reply consumes one
attempt even if the provider has unread PCM: three unread blanks can stop live capture
with recognized words and PCM retained, and after Send they leave the draft and PCM for
Retry. If three mixed provider errors and blanks leave the piece unresolved, its audio
waits for Retry. Startup timeouts while the microphone remains open count toward the
pending piece's three attempts, including timeouts before the service claims its audio.
If a fully read blank splits the original request, the first piece starts a fresh
recording retry allowance for provider errors. The per-piece attempt and time limits
still apply.

A voiced piece can be let go in two cases after three fully read blanks. In the
first case, the piece's place in the first transcript appears known, meaning that transcript has at
least one word left for the piece, matching stays within one million word pairs, and the piece
anchors at the opening or directly after the same words in both transcripts. The second of two
pieces in a row without words never anchors. Letters and digits count as words here, and emoji and
punctuation can stay with recognized text.

When a nonfinal voiced piece has a place that appears known and no other piece is held, White Noise
holds its audio provisionally as it hears the remaining pieces. Once the last piece is heard,
matching must leave at least one word for every gap before White Noise releases the held audio. When
the first transcript leaves no word for the held piece, White Noise keeps the words from both
readings in order and offers Retry with the original audio. It also keeps the audio for Retry when
the first transcript contains just one word that an already transcribed piece also heard. When a
held earlier gap cannot be aligned, already queued or currently owned sealed requests can drain
before White Noise offers Retry. Capture stops and seals unsealed new microphone samples for Retry
along with the gap so those samples do not block recovery.
A final voiced piece without words whose place appears known can still be filled when no other
piece is held. Any further voiced piece without words when one piece is held also waits for
Retry, whether or not its own place appears known, to avoid using the first transcript to assume
both gaps are covered.

When White Noise fills a gap, it uses the first transcript's words from that place, and piece text
stays everywhere else unless the first transcript has more words there. When a later piece makes an
earlier missed piece's place uncertain, or the filled text is shorter than the first transcript, the
words from both readings stay in order. Words heard or spelled differently after a filled place can
appear twice. Both copies of a single shared word next to the gap, and shared words under uncertain
alignment, also stay because removing a copy without reliable word timing could drop a dictated
repeat. If the first transcript also skipped a blank piece's words and matching still leaves
following words for the gap, White Noise can take them for the missing ones, losing the skipped
words after four attempts on that audio (one as part of the whole request and three as a piece).

In the second case, the piece meets the quiet-audio rules described above for that moment. A live
split piece with three fully read blank responses whose words cannot be filled or held for
confirmation from the first hearing can settle only when its peak is below the speech-peak
threshold and the measured level is steady on both sides of one background-level change.
Otherwise, it stays available for Retry even if its peak is quiet. Steady single-level silence can
already release on the first attempt while the microphone is open. After Paste or Send, or whenever
capture ends, the stricter rules for an ended recording apply, including when the second hearing
began before. A piece that meets these rules can settle even when one voiced piece is held. All
other pieces keep their audio for Retry. A kept piece stops recording visibly, retaining the
already heard text and remaining audio. If a piece fails, Retry keeps the unfinished audio, and
recovery preserves the words from the first transcript and the pieces that already gave words,
restoring words at a held piece's position. After a failed Send, the recovered words go to the draft
for review.

After Paste or Send, every resolved piece renews the answer limit described above,
just as any other request does. If capture reports a final piece of all-zero audio,
the split settles at the end of that piece once the capture buffer releases it. A result with
only punctuation before an all-zero final piece has been fed remains eligible for the same
silence check as an empty result. This lets a longer, corrected transcript replace the shorter first transcript before
delivery. No audio is split a second time, so each waiting
request (at most 14 in a full 10-minute buffer) starts at most one second hearing.

After Paste, Send, or the automatic finish after silence, White Noise starts no new
second hearing once second hearings have taken five minutes since that moment. A
second hearing already running may finish within the ordinary answer limits, and White
Noise accepts the first text of each remaining request after those five minutes. Only
time spent in second hearings counts; first hearings of waiting requests do not count,
so a slow first pass does not use up the time, and no cap applies while the person
still records. After the five minutes, a long request with at least 8 seconds of voice
and no words has no first text and is never let go as quiet audio. It is tried again
like any other request without words, and its audio then stays for Retry. The next
recording and a Retry by the person start with a fresh five minutes.

A speech app that hangs still ends in Retry. The pieces replace the request in the
buffer, so a second hearing holds no more audio than before. If there is not enough
memory to measure the voice, or to plan or cut the pieces, the first text is accepted.
When the open chat knows a reply or edit target was removed, active dictation and
ordinary recognition can continue. During a second hearing of finished audio, White
Noise stops before the next request, even after an answer without words. The known
transcript stays with the chat. Retry recognizes the remaining audio and writes the
full transcript to its draft even if the deleted editor is still open and the first
recovery write was refused. Send still checks the original reply target.
If the chat itself was removed,
White Noise discards the recording, and only words that are not in any draft stay
readable. The second hearing applies only to speech apps that receive live audio in
requests of up to 60 seconds, and only to requests of at least 12 seconds; apps that
receive 15-second requests keep their existing replay with context.

When Android silences the microphone because another app took it, the recorder
returns only zeros. After 2 seconds of zeros, White Noise checks with Android and
stops the recording. It shows the "microphone in use" message and keeps the audio
for Retry. When capture finishes normally, White Noise checks for a microphone mute
once more before releasing the recorder. This can catch an interruption shorter than
two seconds. When a queued recording silenced by Android starts its turn, it shows the
same message and keeps its audio for Retry. Paste or Send during the wait for
another recognition attempt still reports a silenced microphone. When Android silences
the microphone after Send and the first draft write is refused, White Noise shows the
microphone-in-use message and offers Retry for the retained audio. The recovered text
stays in the draft for review. Other queued capture endings still drain normally.

Android hides notifications of silent channels on the lock screen by default. The
card's channel therefore has default importance, so that Cancel stays in reach while
the microphone is on. It has no sound, vibration, light or badge, which would also
end up in the recording. The card carries generic text only. Cancel works while
locked; Paste, Send, Retry and Discard need an unlocked device. An app cannot raise
an existing channel, so this one replaces the earlier `composer_dictation` channel
the first time it is needed unless its importance was customized. A channel that
was turned off, minimized or set to Silent stays in use under its original ID.
This keeps Android's user lock when the foreground service starts. Android ignores a lock screen
visibility that an app sets on a new channel, so someone who hid the old category on
the lock screen has to choose that again. The connection card stays on its own
low-importance channel.

Recovery is volatile and never writes raw audio to disk. Force-stop, reboot,
Android Task Manager Stop or exceptional process termination can lose it; foreground
protection does not promise persistence across those operations. Removing the
Activity from recents does not discard recovery because the host continues its
owned lease in `onTaskRemoved`; `stopWithTask=false` explicitly records the
platform default rather than changing that behavior. The
one-second closure watchdog interrupts a stalled recorder instead of merely
assuming closure, while normal completion retains the existing bounded tail.
If native release returns but a broken driver withholds its final read, a further
750 ms grace seals recovery from completed reads; a later driver completion
cannot append to that sealed buffer. A blocked or failed native release never
produces a fabricated microphone-closure acknowledgment.
Logical session/lease generations and a separate notification-action generation
reject obsolete controls after a failure and retry.
Native discard, normal finish and forced closure deliver callbacks on the main
looper. A separate capture generation fences closure during the replacement
window before its new logical target is published.
Discard clears PCM immediately but retains the closing recorder's identity until
native acknowledgment. Stop and release run off the main looper. If a cancelled
caller-audio recorder still holds the service after one second, the controller
requests one more forced close for that capture generation. A timeout, exception
or absent recorder cannot hand the slot to another recording. Transcript-only
recovery uses the same closure watchdog, and a closure exception cannot count as
acknowledgment.
Disposal exceptions still release app audio ownership after recognizer teardown;
they cannot substitute for native closure proof or narrow the microphone type.
An uncertain dispatch retains its in-app explanation without a
recovery lease or expiry notice because retrying that dispatch could duplicate it.
Audio wiping covers current, queued, in-flight and retained recognized-context arrays held at discard time;
it does not promise erasure of copies already released to the provider or garbage collector.

## Special-use declaration

The manifest's special-use subtype covers the user-enabled encrypted connection,
user-initiated dictation/transcription, and bounded on-device recovery. For Play
Console review, the declaration should explain that the user starts dictation,
may leave the app while recognition completes, and can recover unfinished text
or sealed audio after a provider failure. Recovery remains visible via a generic
Open app notification, uses no microphone after capture closes, has a 30-minute
maximum and ends earlier on delivery, Paste or dismissal. This document is the
technical justification; distribution approval is not inferred from tests.
