# Android performance toolkit

This toolkit measures the optimized app rather than a debuggable Compose build.
The Baseline Profile plugin derives two release-like variants from `release`:

- `devZapstoreBenchmarkRelease`: non-debuggable, profileable, and not minified (plain D8 output; see
  [DEX method-size budgets](#dex-method-size-budgets)); used for Macrobenchmark.
- `devZapstoreNonMinifiedRelease`: non-minified, non-debuggable, profileable; used to collect profiles.

Both use the Android debug key and the existing dev application ID
(`dev.ipf.whitenoise.android.dev`). They cannot weaken or replace staging or
production release signing. Direct `adb install -r` swaps preserve the dedicated
fixture account's MDK SQLite state; the state-preserving runner below uses that
path instead of AGP's connected-test install/teardown lifecycle.

The structure follows the Android team's
[Now in Android benchmark module](https://github.com/android/nowinandroid/tree/main/benchmarks)
and [Macrobenchmark sample](https://github.com/android/performance-samples/tree/main/MacrobenchmarkSample).

## Host prerequisites

Install the Android SDK (including Platform Tools for `adb`), `jq`, and ripgrep
(`rg`). The Baseline Profile verifier also needs either `apkanalyzer` from the
Android SDK Command-Line Tools or `unzip` as a fallback. The scripts check these
commands up front and report the missing dependency.

## Local WNPerf device diagnostics

On a debug, PR-preview, or staging build, open **Settings → Help & support →
Developer tools** and turn on **Developer mode**. Open **Diagnostics** to find
**Performance logs**, which is off by default. Enabling it writes only the closed
`WNPerf` timing schema to Logcat for up to 30 minutes. Disabling it stops new
events immediately. The session and its process-local counters are
never persisted, so a process restart also disables ordinary device collection.
The benchmark-selector build is the one exception: choosing that purpose-built
local variant is the runner's explicit opt-in before its cold-start measurement.

### Member activity presentation

`op=group_membership_pending` measures one local add/remove request's `accepted`
phase to its first uncovered transcript draw (`first_local_frame`).
`op=group_membership_projection` separately measures arrival of a new live native
member event (`timeline_subscription_received`, before projection application) to
its first uncovered draw. The latter is not correlated with a local request:
native group events have their own canonical identities and ordering.
Initial pages, older-history loads and snapshot refreshes are excluded. These
are presentation timings, not proof of relay acknowledgement or Welcome delivery.
Hidden reveal frames, prefetched measurements and fully covered rows do not
complete either timing. Request/row keys remain in controller-local memory;
only closed categories, opaque diagnostic counters and timing values are emitted
through the existing opt-in bounded session. Projection traces are capped at 32.

### First-page event cards

`op=chat_open phase=event_card_cache_warm layer=storage` times the cache-only
read that restores a conversation's previously resolved public event cards near
the initial viewport before its first page is shown (#2238, #5641). It is
emitted only when the viewport-near rows (up to 16 rows around the opening
anchor or canonical tail) name `note`, `nevent` or `naddr` references.
`duration_ms` covers the wait for those viewport-near cards' Markdown hydration
plus their batched MDK cache read, and `count` is the number of references
read. While it runs, the page stays unpublished, so every open path (chat list,
notification, share or a restored chat) first composes those rows with their
cards complete. Pages whose event-card references are strictly off-screen
publish at once and warm those off-screen cards asynchronously in the
background; mixed pages hold only for viewport-near cards and warm remaining
off-screen cards in the background. `result=dropped` means the read did not
settle, either because a newer page superseded it or because it exceeded the
200 ms initial card hold budget, after which the page published and each card
resolved itself. A cold-start value near the budget is the encrypted-cache
open, not the network. Later pages keep the existing transcript visible (no
blank screen) and retain the one-second card warm budget.

Every later page — older or newer history, a jump, a return to the latest
messages, a visible-row report, a refresh or a live window — reads the cached
cards of its rows that are not on screen yet before it is applied, so it
publishes once with those cards complete. Nothing is hidden or held: until the
read settles the transcript simply shows what it showed before, so a far jump
keeps the previous messages rather than a blank list, and an optimistic send
stays on screen. The rows' Markdown is parsed once, for both the card read and
the commit. The rows read are those of the window that will be committed: the
subscription's newest installed window, and if a newer one is installed while
the read runs, its new card rows are read too, within what is left of the same
budget. Like the first page's read, it covers every card its rows name, in
batches of 16 and within the budget, nearest the message a jump lands on, or
otherwise nearest the rows on screen (an older page's newest rows, a newer
page's oldest), so the cards a reader meets first are read first. A row already
on screen whose card no read has asked about yet, as a first page cut short by
its budget can leave, is read too. A card found uncached is asked about again
by the next page that brings its row back, since MDK may have cached it
meanwhile; it only keeps an on-screen row from a re-read for 30 seconds. A message
edited while the read runs counts as new and is read again. When the budget
runs out, the page is applied with the one parse and with every batch read so
far; only the unread cards resolve themselves. Only parsed Markdown is carried
onto the committed window, never an older copy of a row. The conversation's
card snapshots hold every card a full window can name (200 rows of up to 3
cards), so one read never evicts what it just read. A page without such rows
is applied at once, as before.

`op=chat_history_page phase=event_card_page_warm layer=storage` records one
such read. `duration_ms` is the binding work alone: the parse and the batched
MDK cache reads, run back to back on a dedicated card-read lane of two IO
threads: each binding call resumes on the lane rather than the main thread, so
the read needs a single main-thread turn, its final resume, however busy the
main thread is while the reader scrolls. `elapsed_ms` runs from the read's start until the caller
has its result, so `elapsed_ms - duration_ms` is time spent waiting for a lane
thread and for the main thread to resume the page. `count` is the number of
rows read for. `result=dropped` means the read did not settle within the
one-second card budget, or failed, after which the page was applied anyway and
each card resolved itself; a dropped read is still recorded once its binding
call returns, so its `duration_ms` shows how long the binding work really took.
The read runs before the `TIMELINE_APPLY` host timing starts, so that timing
stays the apply alone. The warm for the intermediate anchor window before an
older page runs inside the paging lock. Automatic older paging leaves the
unchanged visible anchor out of that warm, so an expired or evicted card can
refresh with the actual older page after its command runs. New and edited
rows still warm before the anchor window applies. Earlier Pixel 9a traces
recorded 23 to 36 ms for that re-centred window warm, with the same one-second
budget. A visible-row report warms outside the paging lock. Live windows
arriving meanwhile queue behind the one being read, as they queue behind any
apply.

### First-page image thumbnails

The same first-page warm reads the persisted display thumbnails of the newest
six visible still images on the page (an album counts only the frames it
shows) into the shared in-memory thumbnail cache, so an
image bubble's first frame after a process start shows its picture instead of
a tint, then a thumbhash, then the picture. Each read is the bubble's own
derivative read moved earlier: it checks the same account, source and
native-retention fences, runs off the main thread, never reads an original or
starts a transfer, and ignores download settings exactly as the bubble does
for a thumbnail it already holds. The reads share the 100 ms profile budget,
so a chat-list open never waits longer than that existing budget: what is read
in time is in memory when the route opens, and the rest load in their bubbles
as before.
Animated images and video keep their own decoders and are not read here.

### Conversation history pages

`op=chat_history_page` covers one page of history in either direction: older,
the operation behind a report that scrolling up is slow, and newer, the page that
brings a saturated window back toward the live tail. Its phases are, in order:

| Phase | Layer | What it measures |
| --- | --- | --- |
| `page_anchor` | `ffi` | Reporting the reader's oldest visible row as the window anchor. Older pages only; absent when the row is not one MDK retains. |
| `page_window` | `ffi` | The window command itself, including any wait for a not-ready window. |
| `page_apply` | `android` | Folding the returned window into the timeline; `count` is the rows it carried. |
| `page_complete` | `android` | The whole page. `result=failure` means the engine did not answer — a deadline or an exhausted not-ready budget — and the reader was left a retry row. `result=dropped` means the page was cancelled before it finished, for example by the screen leaving or the subscription being replaced. |

A `page_window` far larger than `page_apply` is the engine taking time to reach
the request, not the app taking time to render it. A `page_anchor` with no
`page_complete` after it is a page still waiting on the engine: a cancelled page
closes as `dropped`, and a page the engine never answers closes as `failure`
when the window deadline passes.

The same page is also visible in a Perfetto trace as async slices under
`WhiteNoise.conversation.page.*` — `window`, `prepare` (the off-main-thread row
preparation) and `apply` (preparation plus the main-thread commit); the
return-to-latest and exact-message jump commands emit the same `window` and
`apply` slices, so a jump's window swap is counted alongside pages — together
with three zero-length event slices the conversation screen emits:
`edgeStop` when the list comes to rest on its oldest row with more history
behind it and no page landing, `runwayKept` when a page lands while the reader
still has rows before the previous edge, and `edgeReached` when the previous
edge was already on screen. These feed the paging Macrobenchmark below.

To validate a slow journey on a staging device, enable the switch, reproduce one
operation, then open **App info → View logs** and filter for `WNPerf`. Confirm the
lines identify `op`, `phase`, `layer`, bounded timings/counts, and a closed
`result`, and contain no account/group/message identifiers, npubs/pubkeys, URLs,
filenames/paths, notification or message text, ciphertext, keys/tokens, or raw
errors. Turn the switch off and repeat an action to confirm no new lines appear.
White Noise controls future emission only; retention of lines already written to
Logcat is controlled by Android/GrapheneOS.

### Notification candidate admission

`op=notification_post phase=notification_candidate_gate layer=android` measures
the complete read-state gate, including bounded admission and awaiting its native
read. It does not measure when an abandoned synchronous binding actually finishes.
Only gates taking at least 100 ms emit this phase. Fast reads and fail-fast
rejections do not consume the shared 4096-event session budget, leaving room for
`push_recovery` evidence during catch-up. Slow gates still share that finite cap.
The phase contains no account, conversation, message identity or content. An absent
phase can mean a below-threshold gate or inactive diagnostics; it does not prove
that no candidate was checked.

### Account switching

`op=account_switch` follows one switch to a different account, from the
request (`elapsed_ms` is measured from it, including setup routing) through local
preparation, publication and the target chat list's first frame (#3496):

| Phase | Stage |
| --- | --- |
| `cached_chat_rows_ready` | The target's local chat rows were read, before publication. A second line follows when the bound controller sees them. |
| `member_derived_local_ready` / `account_switch_member_derived_deferred` | First-frame member projections were complete, or deferred to the controller. |
| `account_switch_top_bar_profiles_ready` | Top-bar identities were read, when member seeds are skipped. |
| `account_switch_persisted_profiles_ready` | Top-bar and direct-peer profile seeds were read. |
| `account_switch_shortcuts_hidden` | The previous account's Direct Share targets were withdrawn. |
| `account_switch_published` | The target became the active account. |
| `account_switch_bind_start` / `account_switch_seed_bound` | The chat-list controller began binding the target, and bound its seeded rows. |
| `first_local_frame` | The target's local snapshot drew; the trace ends here. |

Row phases carry `count=` rows. Lines carry no account, conversation or
profile identity. Switching back to the current account, sign-in and first
activation are not traced. Debug builds also log the same stages to Logcat as
`account-switch <stage> +<ms>`, so release and debug runs can be compared.

`cached_chat_rows_ready` includes the first-frame avatar decode. Every switch
resets the isolated decoder workers, so on a quick switch it waits only for
avatars already decoded or served by a running worker, never for a worker to
start. On a GrapheneOS Pixel 9a a new worker took 0.4–0.6 s to start, longer
than the 250 ms avatar budget. Before #3496, a switch to an account whose
chats had group photos spent that whole budget and still drew placeholders.

### Unread filter

The chat list prepares an unread snapshot in the background, and the unread filter opens over it (#3586).
`op=unread_prepare` covers reads started while the filter is closed. `op=unread_filter` covers reads
started while it is open and the opened filter's first result:

| Phase | Stage |
| --- | --- |
| `unread_snapshot_read` | One account-wide presented-list read finished. `duration_ms` is the native read. Spans under 5 ms are dropped. |
| `unread_roster_ready` | Participant-folder rosters for the unread candidates resolved. `count=` is the candidates. It runs only for folders with participant rules, and spans under 5 ms are dropped. |
| `unread_filter_first_result_frame` | `unread_filter` only. The frame after the opened filter's complete result was composed. `elapsed_ms` is measured from activation. `result=success` means the snapshot was ready when the filter opened, `result=pending` that the filter waited for it. `count=` is the visible rows. |

The first preparation read starts when the list is mounted, and folder changes start another. While the
filter is closed, a membership change starts one only when the prepared snapshot stops serving the window:
no snapshot is loaded, the last read failed, a chat left the window for an unknown reason, or the window
holds a chat the snapshot never presented. Paging, tail evictions and off-window chats entering the window
start none. Opening the filter starts one reconciling read behind the prepared result, and while it is
open row-level revisions start more. Reads are conflated, so repeated changes never stack. Lines carry no
account, chat or folder identity.

### Interaction latency probes

`op=interaction` measures how long a user-facing interaction takes to reach the screen. Each line names
one closed `interaction=`: `chat_open`, `back_to_list`, `text_send_bubble`, `message_menu_open`,
`search_results`, `account_switch`, `chat_list_fling` or `conversation_fling`. Frame times come from
Android frame metrics: a frame completes at its intended vsync plus its total duration. Every frame
phase's `elapsed_ms` and `duration_ms` run from the input to that frame's completion.

```text
schema=2 app_rev=abc1234 mdk_rev=def5678 session=p#1 op=interaction interaction=chat_open phase=input_dispatch elapsed_ms=4 duration_ms=4 result=success layer=android count=1
schema=2 app_rev=abc1234 mdk_rev=def5678 session=p#1 op=interaction interaction=chat_open phase=first_frame elapsed_ms=21 duration_ms=21 result=success layer=android
schema=2 app_rev=abc1234 mdk_rev=def5678 session=p#1 op=interaction interaction=chat_open phase=useful_frame elapsed_ms=88 duration_ms=88 result=success layer=android
schema=2 app_rev=abc1234 mdk_rev=def5678 session=p#1 op=interaction interaction=chat_open phase=blank_frames elapsed_ms=88 duration_ms=0 result=success layer=android count=3
schema=2 app_rev=abc1234 mdk_rev=def5678 session=p#1 op=interaction interaction=chat_open phase=settled elapsed_ms=402 duration_ms=402 result=success layer=android
schema=2 app_rev=abc1234 mdk_rev=def5678 session=p#1 op=interaction interaction=chat_open phase=jank_summary elapsed_ms=402 duration_ms=31 result=success layer=android count=2
schema=2 app_rev=abc1234 mdk_rev=def5678 session=p#1 op=interaction interaction=chat_open phase=loading_visible elapsed_ms=240 duration_ms=240 result=success layer=android count=1 loading=conversation_initial
```

| Phase | Stage |
| --- | --- |
| `input_dispatch` | From the touch or key event to the handler that began the interaction. `count=1` when a recorded input started it; `count=0` and zero duration when it began at the hook, as for a long press, which starts when it fires, and for a search query typed through the keyboard. |
| `first_frame` | The first frame that completed after the input. |
| `useful_frame` | The first frame that showed the interaction's result: the transcript for `chat_open`, the chat list for `back_to_list`, the optimistic row for `text_send_bubble`, the lifted message for `message_menu_open`, results for the current query for `search_results`, and the existing first local frame for `account_switch`. |
| `blank_frames` | `count=` is the frames strictly between `first_frame` and `useful_frame`. |
| `settled` | `chat_open` and `back_to_list` settle at the first frame after the route settles, flings when scrolling stops, and the others after 100 ms without a new frame. |
| `jank_summary` | `count=` is the frames whose total duration exceeded their deadline, from the input to `settled`. `duration_ms` is the longest frame. `result=dropped` means the interaction did not settle. |
| `loading_visible` | `duration_ms` is how long a full-screen, startup, initial-conversation or search-results loading indicator was visible, from its first draw until it left the screen. `count=1`, and `loading=` names the indicator. It is reported under the open interaction, if any. |

Flings report only `settled` and `jank_summary`, measured from the release. A release that stops within
50 ms was a drag and reports nothing. One interaction is open at a time. A new one ends the previous one,
and an interaction that does not settle within 2 s ends then. Either way the unfinished interaction
reports only the phases it reached, then `jank_summary result=dropped`; nothing is estimated. Frame
deadlines need API 31; API 30 uses the display refresh interval. The message menu draws in a popup
window, whose frames Android does not report to the activity, so its frame ends when the popup commits
it.

The input time is the last touch or key down or up event, kept only while a session is open and only
for one second. A system back gesture or IME text records no event, so a back gesture right after a tap
can start at that tap. `back_to_list` ends its useful frame at the chat list's first draw, which can be
the first exit animation frame. In a two-pane layout the list does not redraw, so the interaction drops.
A keystroke while a `search_results` interaction is open joins it instead of starting another, so each
typing burst is timed from its first keystroke. A keystroke during the 100 ms quiet period after results
appear is not timed. With diagnostics off, every hook is a build flag and a volatile read, and a release
build carries none of them.

### Send and attachment diagnosis

`op=text_send` and `op=media_send` follow one process-local operation from the
optimistic bubble through native admission and the authoritative timeline and
chat-list projections. Slow operations emit `pending_checkpoint_10s` and
`pending_checkpoint_60s` with their current closed send stage. Media sends add
`media_upload_start`/`media_upload_return`, `media_upload_reused`, and
`media_publish_start`/`media_publish_return`, so an incomplete pair identifies
whether upload or publication stopped returning. `media_publish_combined`
identifies native calls that uploaded and admitted the send atomically.
Accepted-pending responses are
reported as durable ownership rather than success, with
`engine_phase_unavailable` making clear that Android cannot see the deeper MDK
queue, MLS, storage, transport, or acknowledgement phases.

Text admission returns without an Android-triggered convergence pass. MarmotKit
0.14.0 wakes its durable queue and schedules convergence independently of the
conversation route. Android leaves the row pending until the authoritative
publication projection arrives. An automatic `retryGroupConvergence` after each
acceptance would hold the group commit lock during native network work, blocking
later admissions; that RPC has a two-minute worker-response deadline before its
post-command catch-up. Retrying a committed, unpublished text reuses its native
projection without readmitting it or invoking host convergence. This dependency
explains a possible minute-scale host wait, not a measured production send duration.

`op=message_forward` follows one forwarding operation from acceptance to its
terminal state. For each source attachment it emits `forward_source_lookup`
(`result=success layer=storage` when the plaintext was already in the Android
memory or disk cache, `result=success layer=mdk` when MarmotKit's retained copy
served it, `pending` on a miss), the `forward_source_download_start`/`_return` pair
around the native source download, and `forward_source_ready` for the whole
materialization; `forward_source_reference_resolved` appears only when an
optimistic reference had to be resolved through native history. Each destination
then emits `media_upload_start`/`_return`, `commit_lock_acquired` (how long the
batch waited for the shared group commit lock, omitted below 5 ms),
`media_publish_start`/`_return` per message and, on an uncertain-publish retry,
`convergence_start`/`_return`. `forward_complete` closes the operation with
`result=success`, `failure` or `dropped` (cancelled) and `count` set to the
completed destinations. A retry that reuses destination references shows
`media_publish_start` with no preceding `media_upload_start`. As with media
sends, a start phase without its return names the phase that stopped
answering, and no line carries a group, account, message, file, hash or URL.

`op=attachment_fetch` distinguishes explicit taps from automatic fetches and
records memory and disk probes, acquisition start, native snapshot and demand,
closed native transfer states, plaintext readiness, cancellation, and failure.
The schema deliberately excludes attachment IDs, hashes, filenames, URLs,
content, byte counts, raw errors, and stack traces. Native per-server attempts,
Blossom byte progress, queue depth, and cryptographic sub-step timings remain
outside Android's current FFI surface; the final native state and first missing
phase are the available localization evidence.

## MDK host timing integration

The 26 bridge stages use the published MarmotKit 0.9.20 `recordHostTiming` API.
Product export now uses environment-specific Aptabase configuration and MDK's
expanded, explicitly accepted Android consent scope. See
[Android usage and diagnostics](product-analytics.md) for the variable names,
first-launch/upgrade behavior, release gates, and pending operator validation.

| Events (`app_` prefix) | Measured work |
| --- | --- |
| `text_send`, `text_reply`, `message_edit`, `message_react` | One native message command attempt |
| `media_upload`, `media_send`, `media_download`, `media_list` | Native transfer, publication or media listing |
| `timeline_read`, `message_search_page` | One timeline page/read, with search pages separated |
| `chat_list_read`, `chat_row_read`, `member_ids_read` | SQLite-backed chat/member projections |
| `profile_read`, `display_name_read` | Native profile/name reads |
| `account_list`, `unread_summary`, `catch_up` | Account listing, unread projection, catch-up |
| `group_create`, `invite_accept`, `group_roster`, `members_invite`, `members_remove`, `admin_promote`, `admin_demote`, `admin_self_demote` | Existing traced group operations |

Each duration uses Android's monotonic elapsed clock, starts after IO dispatch
and ends when the block returns or throws. It includes native suspension/queue
wait, but excludes Android dispatcher admission, surrounding locks, UI decoding,
layout and rendered frames. Cancellation is a failed host attempt, **not** proof
that native publication failed. Retries and paginated reads are separate samples.
Unknown trace names never enter the product registry or timing recorder.

Compare stage duration buckets and outcomes by app version/environment to locate
slow call paths. Custom host events reach Aptabase only; they do not add OTLP
series, raw-duration traces or exact percentiles. The upstream native queue,
projection, acceptance and publication metrics provide the deeper breakdown.
Do not add their percentiles to these overlapping host measurements. Existing
Perfetto slices and the local WNPerf toggle remain independent of export consent.

## Group create and commit latency

Use two release-like builds with the same MarmotKit pin on the same dedicated
fixture. Interleave baseline and candidate runs, and repeat each action at least
30 times per build and condition. Use separate groups or restore the same roster
shape between runs. Start the next trial after delivery settles. Separate
founding with no recipients from founding with recipients, invites with ordinary
members from invites with initial admins, and warm directory state from cold
directory state. Keep online and delayed-relay runs in separate buckets.

Time from the final confirmation input to the first usable conversation frame
for creation, the committed roster for invite and removal, and the new title
after save for rename. Use a fixture that keeps the roster visible for the
membership interaction, or capture the first committed confirmation and verify
the roster separately. A pending row can be timed separately using
`group_membership_pending`. Count partial invites, failures, and retries
separately. Report median and p90 for successful actions with the sample and
failure counts. Compare paired traces before attributing a speedup.

With the app category enabled in Perfetto, the asynchronous
`WhiteNoise.marmot.*` slices bracket the bridge calls for `createGroup`,
`createdGroupDetails`, `inviteMembers`, `removeMembers`, and
`updateGroupProfile`. Compare them to the full interaction. Create/open
diagnostics also report the create and projection phases separately. In
delayed-relay trials, track recipient join or the remote roster/title separately
from the sender UI. Verify one commit per action, canonical state after process
restart, and the existing refusal flow when delivery is stalled.

## Prepare a physical-device fixture

Use a dedicated API 34+ device with animations disabled and a stable power and
thermal state. Emulator results are useful only as smoke tests; do not publish
them as performance numbers.

1. Install the normal dev app: `./gradlew :app:installDevZapstoreDebug`.
2. Sign in with a non-production test identity.
3. Create or receive a group with at least two members. Record its exact display
   name as `GROUP_NAME`.
4. For the one-shot invite benchmark, arrange a pending invitation and record
   its exact display name as `INVITE_NAME`. Re-create this fixture before each
   invite benchmark run because acceptance is intentionally irreversible.
5. Close any system overlays and keep the device awake and unlocked.

The journeys never clear package data. They use real UI actions and the real MDK
store; no Android-side protocol cache or fake performance data is introduced.
On a physical device, every connected-test command must pass
`-Pandroid.injected.androidTest.leaveApksInstalledAfterRun=true`; otherwise AGP
may uninstall the target during teardown and erase the local identity and message
history. After profile collection, restore the normal dev APK in place without
uninstalling or clearing data.

## Populated process-death startup regression

`PopulatedProcessDeathStartupBenchmark#populatedLocalRowsRemainInteractiveBeforeNetworkRelease`
uses the separate benchmark process and the ordinary target Application. Prepare an
owned authenticated fixture with persisted chats and a known `groupName` through
normal app/MDK operations before the run. The test does not reset accounts or
create an Android protocol-data cache.

The host must capture and restore the original connectivity state, make every
internet-capable transport unavailable, and pass `requireOfflineStartup=true`.
When using the state-preserving runner, set `REQUIRE_OFFLINE_STARTUP=true` and
select this class with `BENCHMARK_CLASS_FILTER`; supply the reviewed
`STARTUP_LOCAL_FRAME_BUDGET_MS` as for other startup qualification. This test does
not toggle radios itself and refuses online or switched-user fixtures.

Each of three iterations verifies the populated local list, presses Home, calls
`am kill` for only the fixture user, requires the old process to disappear, and
reopens the retained task. It rejects a retained PID, loading/recovery in place of
the populated local checkpoint, missing rows, or a row action that cannot open
the local transcript before network release. Every restored launch enforces the
reviewed `localFrameBudgetMs` against the launch-to-populated-checkpoint elapsed
time, including UI-automation observation overhead. The runner passes the same
reviewed budget to both this test and its package-replacement reporter. A foreground service that prevents
`am kill` is a failed qualification, not a skipped test. Macrobenchmark's
`killProcess()` uses force-stop and cannot substitute for this ordinary
process-death scenario. Retain the startup traces and instrumentation result
alongside exact APK/source/MDK provenance. Emulator runs qualify behavior only;
physical release-like timings and a reviewed device budget remain separate gates.

## Run Macrobenchmarks

### Isolated media component probe

The expanded upload/download size matrix and machine-readable aggregate
reporting are documented in [media-latency-matrix.md](media-latency-matrix.md).
The first emulator results are in
[media-latency-preliminary-baseline.md](media-latency-preliminary-baseline.md).
The controlled matrix with verified link shaping, its baseline and the latency and memory budgets it enforces are in
[attachment-latency-matrix-2026-10-03.md](performance-data/attachment-latency-matrix-2026-10-03.md) and
[attachment-native-ready-2026-10-03.md](performance-data/attachment-native-ready-2026-10-03.md).

For a diagnostic breakdown of native image downloads, encrypted Android cache
reads/writes, and platform decoding, use `MediaAttachmentLatencyProbe`. This is
an opt-in **debug component probe**, not a release qualification or UI
first-frame benchmark. It uses the separate `dev.ipf.whitenoise.android.medialatency`
package, never an existing dev, staging, or production store.

The probe creates a temporary identity and private group, uploads sixteen distinct
generated approximately 64 KiB PNGs to the configured default media service, and
verifies every download against the corresponding generated bytes. It reads no personal media or accounts.
Only fixed phase names, sample counts, and aggregate durations are exported to
instrumentation output. The test removes its temporary native store, cache, and
cache key after closing the runtime; the remote encrypted fixture remains
subject to the service's retention policy. Neither package is uninstalled.

The accompanying admission regression measures twenty memory-cache admissions
and twenty platform-encrypted disk admissions without permitting a remote fetch.
Each disk sample uses a fresh key to exclude memory-cache reuse; cleanup removes
only entries created by the test. Admission timing is not composed-frame timing.

The encrypted-cache read/write and image-decode measurements are an independent
test, so a failed network scenario cannot prevent their execution. To run just
the offline local phases, append `#measureLocalImagePhasesWithoutNetwork` to the
class selector below.

```bash
./gradlew --init-script scripts/media-latency.init.gradle \
  :app:assembleDevZapstoreDebug :app:assembleDevZapstoreDebugAndroidTest \
  -Pandroid.injected.build.abi=arm64-v8a
adb -s "$ANDROID_SERIAL" install -r -t \
  app/build/intermediates/apk/devZapstore/debug/app-dev-zapstore-arm64-v8a-debug.apk
adb -s "$ANDROID_SERIAL" install -r -t \
  app/build/intermediates/apk/androidTest/devZapstore/debug/app-dev-zapstore-debug-androidTest.apk
adb -s "$ANDROID_SERIAL" shell am instrument -w -r \
  -e class dev.ipf.whitenoise.android.media.MediaAttachmentLatencyProbe \
  -e allowMediaProbe true \
  dev.ipf.whitenoise.android.medialatency.test/androidx.test.runner.AndroidJUnitRunner
```

Verify both APKs' `output-metadata.json` application IDs before installation.
The explicit init script changes only local diagnostic builds, and the test
rejects any other target package. Do not use the general Macrobenchmark runner
below for this probe: that runner intentionally replaces the existing dev app.

The network phase makes 20 sequential native calls for the first image with no
Android plaintext cache, then 20 batches of the sixteen distinct references
through the actual four-slot gate (340 native download calls total, roughly
22 MiB of image payload). The transport and server caches may already be warm;
only the Android plaintext cache is bypassed. Each batch asserts the host
concurrency bound and byte equality. Reports separate per-request latency
including queue wait (320 samples) from whole-batch latency (20 samples).
Local phases use 20 new encrypted-cache entries and the production decoder.
Report first-sample effects through the maximum as well as nearest-rank p50/p95.
The opt-in run has a ten-minute outer guard and may take several minutes.

After fixture upload, the live test snapshots the shipped native aggregate
performance API before and after the download interval, including when a
download fails. `media_probe_native` output contains only twelve fixed phase
names, interval attempt/success/failure counts, duration sums, and numeric
histogram buckets with an overflow count. It does not enable telemetry export
or include unrelated snapshot fields. Native bucket counts are per-bucket, not
cumulative; histogram bounds are not exact measured percentiles. Counter resets,
saturation, or changed bucket bounds fail validation rather than producing a
misleading interval report. A missing phase has zero observations, not a zero
latency, and failed live runs remain failed even if the independent local tests
pass. Do not discard failures or substitute the local timings for network timings.

This probe does not measure receipt-to-visible pixels in a real chat album,
stalled-locator failover, per-request native phase attribution, internal HTTP
concurrency, or a signed release candidate. Those require their own fixtures and representative-device runs;
passing this diagnostic must not be treated as proof that all field latency
tails are eliminated.

### Still-image worker lane throughput

`MediaWorkerThroughputDeviceTest` compares still-image transport variants on one
APK, device and synthetic corpus: cold first thumbnails, first images in new
conversations, idle thumbnails and viewer decodes, the six-operation mix,
24/48/96-request bursts within one conversation, a mixed burst across
conversations, a cold chat list and overlapping scroll rounds. It records latency, admission wait, eight-second admission
timeouts, worker starts, live worker processes and caller FD/RSS. It is an
opt-in `ManualDeviceFixture`; run it with `am instrument` on a disposable
emulator or dedicated device, in ABBA order. The procedure and record format are
in [the still-worker baseline](media-worker-baseline.md#matched-throughput-comparison);
the #3373 results and accepted budget are recorded with the
[domain-bound worker generations](media-containment.md#domain-bound-worker-generations). Measure worker
PSS separately with `dumpsys meminfo`; RSS counts shared zygote pages per process.

### Deterministic Android media regressions

Run `MediaDownloadHostRegressionTest` for the actual app-state download and
encrypted-cache path with a suspended synthetic native boundary, and
`MediaImageBubbleLatencyTest` for the production Compose image bubble. The
host tests assert distinct-request ownership, four-slot admission, explicit
priority promotion, useful progress alongside a delayed native call, no
host retry loop after native timeout/integrity failure, account isolation, and
cache reuse after the caller leaves and returns. The Compose tests cover decoded
thumbnail first-frame rendering with a frozen frame clock, cold encrypted-index
hydration, and recomposition/navigation while a download is in flight.
Cold cached image bubbles and album tiles now load even when automatic
downloads are disabled. A cache-only read never falls through to the native
download API: corrupt or evicted entries return to the explicit download
affordance. The tests authenticate a deliberately damaged encrypted entry and
assert zero native calls, and tracked screenshots cover standalone light/dark
rendering and a loaded three-tile album.
If policy grants network access during a failing cache-only read, materialization
restarts with that new permission instead of leaving the image on a spinner.
Separate bubble/tile regressions hold the real encrypted read across this policy
change and assert exactly one native request followed by visible image content.

These tests do not reimplement native locator fallback. The pinned native
artifact disables loopback blob endpoints, and its exported constructors do
not expose the Rust-only opt-in. A mocked 10-second delay would not verify that
implementation. The real 12-second fallback assertion therefore still needs
a controlled public HTTPS service with a deliberately stalled first candidate
and valid later candidate; do not weaken TLS or address validation to run it.
Native HTTP concurrency and transport/integrity/crypto phase attribution remain
separate from the Android ownership counters.

### App journeys

Run startup plus the repeatable group-open journey without allowing AGP to
remove the authenticated target package:

```bash
ANDROID_SERIAL=<device-serial> \
  STARTUP_LOCAL_FRAME_BUDGET_MS=<reviewed-device-budget-ms> \
  scripts/run-performance-benchmarks.sh "$GROUP_NAME"
```

For startup scoring, set `STARTUP_GROUP_NAME` to a fixture group visible without
scrolling after a fresh launcher start. The cold Macrobenchmarks record both the platform's
first draw and the launch-to-visible-row checkpoint
(`startupLocalCheckpointMs`). The checkpoint includes accessibility observation
overhead and validates the named row. Without that startup-specific argument the cold
benchmark only checks that the chat-list action is visible. Inspect Perfetto for
work that overlaps, including the first local chat-list and profile reads.
Overlapping phase durations cannot be added to estimate startup time.

The script builds the normal dev and release-like APKs, replaces the dev app in
place, invokes only the startup and group-open before/after methods, and pulls
JSON plus Perfetto output into `benchmark/build/outputs/manual/`. Its exit trap
restores the normal dev debug APK even when a benchmark fails. Both target and
benchmark APKs are installed or updated in place; the runner never uninstalls a
package, so authenticated app data remains intact on a personal physical device.

Before the controlled Macrobenchmark iterations, the runner also records the
first cold launch after that in-place replacement. The explicitly selected
release-like benchmark build emits privacy-safe `WNPerf` startup milestones for
the system-splash handoff and the first authoritative local chat-list frame. The
host runner requires a cold Activity
launch, requires both milestones, rejects a Compose handoff at or beyond two
seconds, and rejects the first local frame when its conservative upper bound exceeds
`STARTUP_LOCAL_FRAME_BUDGET_MS`. Choose and review that budget from repeated
release-like measurements on the named device **before** the acceptance run; do
not pick a larger value after seeing a failing measurement. There is no default
budget. The startup/default suite rejects a missing budget before changing the
device; a filtered non-startup journey without one does not produce a qualified
startup report. It writes the exact APK SHA-256, named device/API/build fingerprint,
Activity launch timing, splash handoff timing, time to first app-owned Compose
UI, and time to local Ready state to:

```text
benchmark/build/outputs/manual/<UTC timestamp>/package-replacement-startup.json
```

The accompanying install, Activity launch, startup-log, and device-state files
are retained beside the JSON so a published result is auditable. This journey
measures an actual `adb install -r` package replacement and never clears app
data; a normal dev debug APK is restored in place on every exit path.

For a focused rerun, set AndroidJUnitRunner's comma-separated class filter via
`BENCHMARK_CLASS_FILTER`; the script still uses the same state-preserving path.
The group title argument is optional when the selected method does not use the
existing-group fixture. Every run retains `instrumentation.log` plus before/after
device, battery, and thermal metadata beside its JSON and traces.

To capture the Android recovery resource baseline, use the guarded network
journey on a supported physical Pixel:

```bash
ANDROID_SERIAL=<device-serial> \
  ALLOW_NETWORK_TOGGLE=true \
  BENCHMARK_CLASS_FILTER="dev.ipf.whitenoise.android.benchmark.NetworkRecoveryBenchmark#validatedNetworkRecoveryPower" \
  scripts/run-performance-benchmarks.sh
```

This explicit flag authorizes five controlled airplane-mode cycles. The runner
captures the exact original airplane-mode state before replacing the APK and
restores it from the exit trap on success or failure; the instrumented test has
its own restoration fence as well. App data is preserved throughout because the
runner continues to use only in-place APK replacement.

Each iteration starts from the authenticated chat list, settles online work,
goes offline outside the measured trace, then measures a fixed 25-second
offline-to-online recovery window. The result includes UI frame timing, peak
target-process heap and anonymous RSS, system CPU/network/memory energy, the
number and summed duration of bounded recovery attempts, native catch-up time,
and any push-wake-lock duration. The accompanying Perfetto trace exposes target
process scheduling for CPU-time analysis.

Treat the power categories as system-wide hardware energy, not app-exclusive
attribution: the operating system and radio transition are part of the sample.
Compare repeated runs on the same device, build, fixture, brightness, battery,
network, and thermal state. Do not compare absolute values across devices, and
do not set a fleet-wide threshold until representative baselines exist.

#### Local-first responsiveness comparison

Use one physical device, one synthetic account and the same fixture for both
revisions. Keep the Android build variant, compilation mode, theme, window
size, font scale, refresh rate and network state fixed. Put a DM and an
encrypted group with distinct, previously downloaded pictures at the top of
the list. Give each a recognizable title and last message. Include an
image-free chat and a genuinely missing picture to exercise valid fallbacks.
Repeat with a large account and use the same target group in every run.

Name the commit of both builds next to every before/after table. `git diff
BEFORE AFTER` may contain only the change being measured. If it contains anything
else, such as another PR's changes, label the table as a comparison across PRs and do
not use it to tick an acceptance criterion.

Compare force-stop cold startup, ordinary process death, warm resume and opening
a visible conversation. Use the populated offline test above to verify that a
retained row opens before a relay is reachable. Repeat online with pending
catch-up so that contention is represented. Keep single-pane and expanded
layouts in separate measurements. Alternate baseline and candidate in blocks
of ten launches and retain raw samples, p50 and p90. Use the same compilation
mode for each comparison and record the APK digest, MDK revision and device
build. Treat package replacement as a distinct journey.

Inspect frames in a separate visual pass. Use a fixed camera or screen
recording at the highest available frame rate, with the settled offline
screen as a reference. Inspect the first app surface after the system splash
and the first frame containing the fixture rows. Record intermediate startup
or recovery screens, the visible titles and previews, and whether each of the
two locally stored pictures is already present. Check the same properties
on first conversation entry, after Back, and after account switch. Use an
account with different pictures to detect stale pixels crossing accounts.
Accessibility timing and the startup log cannot prove which pixels were drawn.

Accept a change only when the useful screen keeps the right local data and
pictures, or uses the expected fallback for absent data, and the measured gain
repeats across blocks. Track startup surfaces and avatar misses per journey
alongside the latency distributions. Use frame overrun and transcript-open
latency to detect work shifted into the user's first interaction. Preserve
app-lock, onboarding and startup error coverage as separate fixture cases.

### Idle background-delivery baselines and push-burst power

For the screen-off reconnect scenario use
`NetworkRecoveryBenchmark#backgroundValidatedNetworkRecoveryPower` with
`QUALIFICATION_USER_ID` and `ALLOW_NETWORK_TOGGLE=true`. It selects Push, checks
validated internet, backgrounds the app and turns the screen off before taking
Wi-Fi and cellular offline. The measured 25-second window restores connectivity
and requires genuine internet validation while the screen stays off. Both the
test and host cleanup restore the original Wi-Fi and airplane-mode switches.
Run one sample per invocation, then repeat balanced independent rounds.
The existing foreground `validatedNetworkRecoveryPower` measures UI recovery;
its energy result cannot qualify a background campaign.

`BackgroundIdleBenchmark` ([#2786](https://github.com/marmot-protocol/whitenoise-android/issues/2786))
measures the three remaining delivery postures the recovery benchmark above does
not cover, plus a representative push burst. Unlike the recovery journey, these
methods run no UI interaction inside the measured block; each is a fixed sleep
window while the app sits backgrounded, so only `idleMetrics()` applies (no
frame timing).

The product has no third "delivery entirely disabled" mode — it always resolves
to push or local/keep-connected (see `NativePushDelivery.resolvedNotificationDeliveryMode`).
`idleWithDeliveryDisabledPower` uses a controlled disposable fixture: Push
selected so the Local stream is off, the fixture Firebase receiver disabled so
FCM cannot enter, and notification permission revoked. It resumes the process
after permission/component changes, requires it to stay alive and screen-off,
and restores both exact platform overrides afterward. This experimental floor
is not a third product mode or a claim that background Android/GMS activity ceases.

```bash
ANDROID_SERIAL=<device-serial> QUALIFICATION_USER_ID=<disposable-user-id> \
  BENCHMARK_CLASS_FILTER="dev.ipf.whitenoise.android.benchmark.BackgroundIdleBenchmark#idleWithDeliveryDisabledPower" \
  scripts/run-performance-benchmarks.sh
```

Swap the method name for `idleWithNativePushPower` or `idleWithKeepConnectedPower`
to capture the other two postures. All three default to a 60-second idle window
in one iteration per invocation. A sleeping screen may engage a secure keyguard,
so repeat independent invocations after unlocking. Short overrides are smoke
checks only and cannot establish energy budgets:

```bash
IDLE_WINDOW_MS=10000 \
  BENCHMARK_CLASS_FILTER="dev.ipf.whitenoise.android.benchmark.BackgroundIdleBenchmark#idleWithKeepConnectedPower" \
  scripts/run-performance-benchmarks.sh
```

`pushBurstPower` observes the receive-side push-wake/catch-up cost of several
messages arriving together, which is a different thing from
`SecondaryAccountNotificationNavigationMacrobenchmark`'s UI-reaction-time
measurement against notifications already sitting in the tray — the burst must
arrive *during* the measured window here, not before it. It runs a single
iteration; watch `adb logcat -s BackgroundIdleBenchmark` for the "send the push
burst now" line, then send at least five messages with distinct fresh fixture
bodies from a disposable second account before the window closes. Set
`NOTIFICATION_TEXTS` to those bodies using the existing `;;` delimiter. The
benchmark requires temporary listener access on an explicitly named disposable
Android profile, counts each matching body once, rescans existing matching
cards for every generation, and fails if the full burst is absent at the deadline.
Actual Android posting time must follow the window start; delayed setup callbacks
and ambiguous wall-clock changes cannot qualify. The listener
ignores other profiles and packages before reading extras, emits no payloads, clears the
fixture bodies, and restores its prior access on exit:

```bash
QUALIFICATION_USER_ID=<disposable-user-id> ALLOW_RECEIPT_LISTENER=true \
  NOTIFICATION_TEXTS="<fresh-body-1>;;<fresh-body-2>;;<fresh-body-3>;;<fresh-body-4>;;<fresh-body-5>" \
  BENCHMARK_CLASS_FILTER="dev.ipf.whitenoise.android.benchmark.BackgroundIdleBenchmark#pushBurstPower" \
  scripts/run-performance-benchmarks.sh
```

Same caveat as the recovery baseline: system-wide energy, same-device
comparison only, no fleet-wide threshold until representative baselines exist.

### Hosted qualification artifacts

Run `just precommit` and affected local tests under the
[CI request policy](ci-request-policy.md#local-precommit-gate). Build device
qualification artifacts on GitHub.

Dispatch `android-staging-apk.yml` on `develop` after the reviewed candidate
lands, with `background_fixture=true` for configured Dev debug, benchmark target
and test APKs. The `android-background-fixture` environment supplies the Dev
Firebase client and staging push gateway configuration. Ordinary PR previews
disable push. The artifact records the source SHA, workflow run and attempt,
MDK revision, package identities and SHA-256 hashes.
Keep downloaded artifacts and raw device traces in private qualification storage.

Android shares a package's APK across user profiles. Before updating a configured
Dev package on a personal phone, preserve its exact installed APK and a fresh
private data backup. Use only an explicitly authorized disposable profile for
accounts, fixture messages and settings. Never uninstall, clear data, or restore
an older database. Follow the workspace's device migration recovery runbook.

`python3 scripts/background_fixture_artifacts.py verify <artifact-directory> <source-sha>`
checks downloaded identity. Its `prepare` command accepts the preserved original
Dev APK, an **existing** development keystore and SDK `apksigner`. It can change
signatures only: all compiled ZIP entries must remain identical to hosted bytes.
It never generates keys or installs apps. The runner additionally verifies actual
APK package identities, matching signers, unchanged installed original bytes,
and identical arm64 MDK runtime bytes before any device mutation.

Run the benchmark script with `BENCHMARK_APK_DIR`, `ORIGINAL_DEV_APK`,
`QUALIFICATION_USER_ID`, SDK `APKSIGNER` and `AAPT`, and the selected device serial.
It skips Gradle completely in this route. Switch to the authorized profile first.
Process selection, installs, instrumentation and output storage are profile-scoped;
the prebuilt route temporarily disables Dev in other installed users to prevent
their accounts from starting with fixture configuration. The exit trap restores
the preserved original Dev APK in place before restoring their exact overrides.
If restoration fails or competing code appears, those users remain protected;
the captured override file identifies the recovery state. A concurrent Dev
installation invalidates the campaign. Ownership checks run before instrumentation,
after measurement and before restoration; the runner refuses to overwrite unexpected
code. Resolve the competing install and take a new private backup before retrying.
The host also captures and verifies fixture notification permission, FCM receiver
override and receipt-listener access, restoring them even if instrumentation dies.

### Direct platform collector for disposable-profile diagnostics

When secondary-profile Macrobenchmark file access fails, an explicitly guarded
on-device worker can source `scripts/background_perfetto.sh` and call
`background_perfetto_start <config> <fresh-trace-path> <private-launch-log>`.
Push the helper/config to the worker's owned directory first. The function returns
one positive collector PID after data-source startup. Source it with Android's
`/system/bin/sh` (mksh), which supports its `local` and `pipefail` extensions;
strict POSIX shells are not supported. Use an exclusively owned directory: the
trace path is opened later by Perfetto, so path checks cannot prevent competing
writers. The worker remains responsible for deadlines, process ownership,
finalization, state restoration and
trace validation. It neither changes app/profile/network settings nor qualifies
a battery campaign by itself.

Perfetto runs in a separate SELinux domain. A configuration redirected from a
shell-data file can become unreadable even after the shell opened it. The helper
pipes config through `cat` and both diagnostic descriptors through `tee`, so
shell-domain processes perform file access. Pipeline failure, missing/ambiguous
PID and a pre-existing trace path reject the start. Diagnostics are reserved with
`noclobber` before launch and `tee` appends instead of truncating; a log created
between the initial checks and reservation rejects the start. Rejected diagnostics
remain private instead of disappearing into inaccessible file descriptors. See
[Perfetto's Android tracing guide](https://perfetto.dev/docs/learning-more/android).

On the stock Pixel, the original file-stdin launch rejected the config as empty
with a SELinux read denial. Identical piped config and the checked-in helper each
produce parseable five-second smoke traces; invalid config is rejected with
nonempty retained diagnostics. These charging system-only probes establish the
collector repair, not reconnect behavior, fixed-window energy or delivery.

The [8–9 October Pixel report](performance-reports/2692-pixel-report-2026-10-09.md)
retains anonymous measurements, rejected campaigns, delivery observations and
restoration evidence. Its incomplete acceptance assessment must not be treated
as tracker closure or battery savings.

Keep an active, unsaturated bounded phase session for each diagnostic window.
The local phase sink expires after 30 minutes and caps output at 4096 events; a
missing callback phase without a verified active session is not proof that FCM
never reached the app. Renew sessions only in unmeasured fixture setup, retaining
the previous export and recording the setup change.

### Resource campaign acceptance

`python3 scripts/background_delivery_report.py <campaign.json>` validates measured,
anonymous records for all five scenarios. Its field contract is defined by
`CAMPAIGN_FIELDS`, `RUN_FIELDS` and `RESOURCES` in the script. Supply exact source,
artifact and MDK provenance, device model/API/build, scenario-specific budgets,
and actual measured records. Unknown fields are rejected without echoing values.
Missing platform measurements must stay missing; never replace them with zero.
The current resource vector covers CPU/network/memory rail energy, wake-lock and
service duration, and recovery attempts. Scheduled work and UID network activity
remain independent trace/device evidence in the [device matrix](battery-device-matrix.md).

Collect at least five balanced rounds per scenario in a shuffled order, fixed
windows and network/charging posture, with screen off, a live fixture process,
verified mode/permission, and restored state. Idle requires 60 seconds, reconnect
25 seconds and push burst 30 seconds. The validator's initial repeatability rule
rejects a temperature spread above 2°C or an energy range above 25% of the median.
These are conservative campaign screening rules, not fleet budgets. Preserve
rejected samples and diagnose noise rather than dropping outliers.

Set and review budgets from controlled baselines **before** retry/wake/service
changes, then compare matched rounds and trace the dominant cost. A passing
report always leaves tracker completion false: reviewed budget provenance,
before/after attribution and the holistic device matrix remain required. Rail
energy includes system activity and cannot establish app-exclusive mAh savings.

### Report-only battery eval

Start on a dedicated Pixel with the disposable profile and authenticated fixture
described above. Run the same release-like target APK in both arms (A/A).
Begin with Push idle and add Local idle, the disabled fixture floor, a
five-message Push burst, and reconnect as those fixtures are ready.

| Scenario key | Existing benchmark method | Default window | Headline metric |
| --- | --- | --- | --- |
| `push_idle` | `BackgroundIdleBenchmark#idleWithNativePushPower` | 60 s | Average measured mW |
| `local_idle` | `BackgroundIdleBenchmark#idleWithKeepConnectedPower` | 60 s | Average measured mW |
| `disabled_idle` | `BackgroundIdleBenchmark#idleWithDeliveryDisabledPower` | 60 s | Average measured mW |
| `push_burst` | `BackgroundIdleBenchmark#pushBurstPower` | 30 s | mJ per five-message burst |
| `reconnect` | `NetworkRecoveryBenchmark#backgroundValidatedNetworkRecoveryPower` | 25 s | mJ per completed catch-up |

1. Use [hosted qualification artifacts](#hosted-qualification-artifacts) and
   the existing state-preserving runner. Run one benchmark method per
   invocation with the disposable profile in the foreground before setup.
   For the hosted route, run the collector from the APK's source revision.
   Use Wireless debugging for setup and collection, and physically disconnect
   power for each measured window. Confirm actual unplugged flags, a screen-off
   window, and the fixture process and posture for every sample. Keep the same
   OS build, network and relay fixture, battery policy, and charge range.
2. Collect at least five adjacent pairs for each scenario. Alternate the order
   (A then B, B then A), let the device settle between samples, and record the
   actual measured duration from the trace. Discard neither failed deliveries
   nor outliers. Use a fresh set of five disposable messages per Push burst.
   For reconnect, queue the same count of fresh messages while offline and
   independently verify the canonical backlog and retry count within the window.
   The reconnect benchmark proves validated connectivity, so retain separate
   evidence that White Noise completed catch-up on time. A Wi-Fi outage can
   also disconnect the host's Wireless debugging session. For offline scenarios,
   use the [on-device collector](#direct-platform-collector-for-disposable-profile-diagnostics)
   and retrieve the trace after connectivity returns.
3. Run the A/A report. For a candidate run (A/B), keep A as the same calibrated
   APK, use the candidate as B, and repeat the scenario with the same measurement
   setup. Use a benchmark harness with the same measurement configuration and
   preserve fixtures in place. Rerun A/A after changing the device build or
   measurement setup, or when A/A is unstable.

```bash
python3 scripts/battery_eval.py same-apk.json > calibration-report.json
python3 scripts/battery_eval.py candidate.json --calibration same-apk.json > battery-report.json
```

The input is a local JSON campaign with `schema: 1`, `device` (`model`, `api`,
full build fingerprint as `build`), `network` (`wifi` or `cellular`), `method`
(`macrobenchmark` or `perfetto`), and `fixture_sha256` (the hash of a private
fixture setup identifier covering the unit, profile, and configuration).
Include `a` and `b` provenance objects with `source_sha`, `target_apk_sha256`
of the installed benchmark target, and `mdk_sha`. Both provenance objects
are identical for A/A. The `scenarios` object maps each measured scenario to:

- `window_ms` for the planned window shared by both arms, `expected_messages`
  (zero for idle, five for Push burst, or the planned backlog for reconnect),
  and `max_recovery_attempts` (the predeclared cap for reconnect, zero otherwise).
- `pairs`, an array of two-sample arrays in actual capture order. Each sample
  records `arm` (`a` or `b`), `duration_ms`, `temperature_decicelsius`,
  booleans `charging`, `screen_off`, `process_alive`, `restored` and
  `permission`, plus `mode` (`push` or `local`), `received`, `duplicates`,
  `receipt_before_window_end`, and `recovery_attempts`. For idle, record
  zero received and a false receipt flag. When the disabled fixture is in
  effect, record Push mode and the revoked notification permission.
  Idle reports average power using each sample's measured duration, which
  must be within 5% of `window_ms`. Push burst and reconnect compare total energy over one fixed slice of
  `window_ms` from the start of the measured window, the same length in
  both arms and in A/A. Each trace must reach the slice end, so
  `duration_ms` is at least `window_ms`, with no upper limit. Count `received`, `duplicates`,
  `receipt_before_window_end` and `recovery_attempts` within that slice.
- For Macrobenchmark, set each sample's `benchmark_json` to the path of its
  unmodified one-iteration `*-benchmarkData.json` relative to the campaign
  directory. Set `capture_sha256` to that file's SHA-256. For direct Perfetto
  collection, set `capture_sha256` to the private trace's digest and supply
  `energy_uws` with `total`, `cpu`, `network` and `memory` from the measured
  slice. Benchmark energy spans the whole trace, so a Macrobenchmark Push
  burst or reconnect sample is usable only when its trace lasts exactly
  `window_ms`. Otherwise, take the fixed slice from the retained trace and
  report it with the `perfetto` method. Sum the same available hardware
  rails for all samples across A/A and A/B. For a verified delivery failure
  without an energy report, record the failed delivery counts and use null
  for `benchmark_json` or `energy_uws`.
  Use a digest of the retained failure evidence if a capture was unavailable.

The A/A noise floor is the largest absolute paired percentage change observed
on that scenario. Each capture digest may appear once among the scenarios
that reach a result: a calibration, a verdict or a delivery failure. A verdict
counts its A/A captures as well. Inconclusive scenarios, including unstable or
unmatched calibrations, hold no digests. When two scenarios with results share
a digest, both become inconclusive, so scenario order never matters. An A/B
scenario is calibrated only by an A/A scenario that its own calibration
report would show as calibrated. A/A requires a
temperature spread of at most 2°C and a total-power or energy range of at
most 25% of its median. A/B checks the combined temperature range against
the same limit and reports the paired median and range against the floor.
Every report keeps each pair's change in capture order as `paired_change_percent`.
Delivery failure suppresses an energy verdict. Missing evidence and unstable calibration are inconclusive. The command
always reports the evidence status as JSON and exits successfully for evaluation
outcomes, including higher energy. Keep the campaign inputs and raw traces
private. The battery measurements are advisory and need no PR status check.

To measure group creation separately, use the state-preserving runner with an
explicit mutation argument. This creates ten persistent MLS groups:

```bash
BENCHMARK_CLASS_FILTER="dev.ipf.whitenoise.android.benchmark.GroupFlowsBenchmark#createGroupConversationOpen" \
  CREATED_GROUP_PREFIX="Benchmark group <run-id>" \
  scripts/run-performance-benchmarks.sh
```

`CREATED_GROUP_PREFIX` is an explicit mutation guard: the creation benchmark is
skipped unless it is supplied, because each of its ten measured iterations
creates and syncs a persistent MLS group. Omit it when measuring only startup
and the repeatable group-open journey.

To measure row tap to the first visible conversation transcript, run the warm
re-open and cold-process variants against the same cached group fixture:

```bash
BENCHMARK_CLASS_FILTER="dev.ipf.whitenoise.android.benchmark.GroupFlowsBenchmark#openGroupConversationVisible,dev.ipf.whitenoise.android.benchmark.GroupFlowsBenchmark#openGroupConversationVisibleCold" \
  scripts/run-performance-benchmarks.sh "$GROUP_NAME"
```

The warm method opens and closes the conversation once during each unmeasured
setup block. The cold method restarts the app process, waits for the local chat
list, and then measures the first conversation open. Both end the measured
`firstTranscriptVisibleMs` section when the transcript's anchored, non-empty
Compose node first intersects the physical display. `routeSettledMs` covers the
same tap through the frame after the 240 ms route tween completes, and frame
timing spans that entire measured block. Warm setup waits for both the chat
list's settled-route marker and disposal of the outgoing conversation controller,
so the measured reopen cannot reuse the short exit-retention window. Report median,
P90, and frame-overrun/jank metrics from the retained benchmark JSON; do not
substitute debug-build timings.

Run the one-shot invite journey by filtering to its test method:

```bash
BENCHMARK_CLASS_FILTER="dev.ipf.whitenoise.android.benchmark.GroupFlowsBenchmark#acceptInviteConversationReady" \
  INVITE_NAME="$INVITE_NAME" \
  scripts/run-performance-benchmarks.sh
```

Run the two scroll journeys against the same cached fixture. Set `GROUP_NAME` to
the fixture conversation's exact display name. The chat-list journey runs on
the list, and the conversation journey opens that group.

```bash
CHAT_LIST="dev.ipf.whitenoise.android.benchmark.ChatListScrollBenchmark#chatListScrollBaselineProfile"
CONVERSATION="dev.ipf.whitenoise.android.benchmark.ConversationScrollBenchmark#messageListScrollBaselineProfile"
BENCHMARK_CLASS_FILTER="$CHAT_LIST,$CONVERSATION" \
  scripts/run-performance-benchmarks.sh "$GROUP_NAME"
```

### Conversation paging journeys

`ConversationPagingBenchmark` measures history paging the way a reader meets it:
long flings that cross several 50-row page boundaries and the 200-row window
cap, in both directions, plus the two moments a bounded window is most visible.
It needs a fixture conversation holding **at least 300 messages**. On a debuggable
build, turn on **Developer mode** at **Settings → Help & support → Developer tools**
and choose **Seed conversation fixture**. Use a private test group because every member
receives the numbered synthetic messages. Record that group's exact
display name as `GROUP_NAME`.

```bash
BENCHMARK_CLASS_FILTER="dev.ipf.whitenoise.android.benchmark.ConversationPagingBenchmark" \
  scripts/run-performance-benchmarks.sh "$GROUP_NAME"
```

The runner's package-replacement cold-start report is not part of this journey.
If the release-like launch does not emit both startup milestones within its
wait — a busy engine after a large seed can push the first local frame past
it — pass `REQUIRE_STARTUP_MILESTONES=false` to continue with the chat-list
preflight alone; the paging results do not depend on that report.
`PAGING_DEEP_FLINGS=<n>` deepens the three deep journeys beyond their default
twelve flicks (passed to the benchmark as `pagingDeepFlings`); about forty-five
flicks on a 1,000-row fixture carry the transcript past the app's 600-row
retention cap, which is where the main-thread apply cost has to be read.

| Method | Journey |
| --- | --- |
| `deepOlderFling` | Twelve flicks into history without pausing. |
| `returnFlingAfterDeepHistory` | The same distance back toward the newest row, through the newer-page path. |
| `jumpToNewestAfterSaturation` | Jump-to-newest once the deep fling has evicted the tail from the bounded window. |
| `momentumHandoff` | Six flicks 150 ms apart, each landing while the previous fling still coasts. |
| `olderFlingWhileEngineCatchesUp` | The deep fling started right after a cold process launch, while sync catch-up owns the engine. |

### Unread-mention jump investigation

`jumpToUnreadMentionFromHistory` taps the real @ control and reuses the paging/frame
trace report. It is opt-in: the normal paging fixture is not an unread-mention fixture.
Use a private synthetic group and a second account to prepare more than 50 real unread
messages, with the only unread mention in the final message. The receiving account must
start at a saved older reading position with a uniquely identifiable synthetic row visible.
Use exact synthetic start and target text (including the rendered mention) as selectors.
Record fixture ID, unread count, source/APK hash, device, viewport, thermal/battery state and
whether the target is already loaded or the window changes during navigation.

```bash
MENTION_FIXTURE_ID="paired-sample-a" \
MENTION_START_TEXT="synthetic older anchor" \
MENTION_TARGET_TEXT="synthetic final mention text" \
MENTION_UNREAD_COUNT=60 \
BENCHMARK_CLASS_FILTER="dev.ipf.whitenoise.android.benchmark.ConversationPagingBenchmark#jumpToUnreadMentionFromHistory" \
  scripts/run-performance-benchmarks.sh "$GROUP_NAME"
```

This journey uses `CompilationMode.None()` and exactly one iteration: neither compilation
warm-up, a tail jump nor repeated open/close may consume the target before measurement.
Opening or attempting a jump consumes the fixture even if the run fails. Re-provision an
equivalent fixture through normal message/read flows for every additional sample; do not
reset native caches or read state. The supplied unread count/final-only condition is a
fixture declaration, not an automatic audit of the history. A missing start row, @ control
or target fails the journey. Target text and a disappearing sole-mention control alone
can also result from ordinary visible-row reading. Run the paging trace report gate:
only a completed journey with one ordered, same-process landing qualifies as a reached
sample. Keep unqualified raw results, but exclude them from successful-sample medians.
Neither reached landing nor these UI observations establishes frame smoothness.

Compare independent samples before/after on matched builds and conditions, including mixed
tall text/media, cold measurement, keyboard/composer-reduced viewport, window/header changes
and cancellation. `WhiteNoise.conversation.mention.*` slices separate total, availability,
bounded approach, initial positioning, animation, layout waits and each correction write;
existing page window/prepare/apply slices separate runtime and main-thread work. These contain
operation names only. The report adds phase sums and correction counts to frame P50/P90/P99,
worst-frame and >32 ms evidence. A missing phase is unmeasured, never proof of zero cost.
Successful placement or elapsed time alone does not establish smoothness.

For CPU attribution, an active local performance-diagnostics session plus system tracing
emits synchronous `WhiteNoise.conversation.measure.transcript` and
`WhiteNoise.conversation.compose.{row,bubble,text}` sections. They contain only closed
operation labels, emit no per-row WNPerf events, and stop admitting work when the session
expires. Nested durations are inclusive; measure child-only recompositions at the executed
text body rather than assuming every row or bubble parent recomposed. Pair these sections
with scheduling and CPU-frequency counters before attributing a slow frame to source work.

On the shared Hermes fixture, the guarded installer permits audited staging or exact-head
signed stable-preview artifacts, not unsigned dev/benchmark app APKs. Do not run this host
script there to bypass remote-first builds or the install gate. Use the approved signed
preview and a guarded manual @ tap/Perfetto capture for that fixture; report missing app
slices when GrapheneOS cannot emit them. Automated benchmark execution requires an admitted,
authenticated dev fixture on a compatible host. No additional always-required CI job is added.
The stutter cause remains unmeasured until these traces are collected; this instrumentation
is not itself a performance fix.

Beyond the scroll metrics below, each method reports the paging slices from the
[Conversation history pages](#conversation-history-pages) section: `windowCommandCount`
(every window command the journey issued — older and newer pages, but also
return-to-latest and exact-message jumps, which emit the same slice; the older
page boundaries a reader crossed are `runwayKeptCount + edgeReachedCount`, and a
fling journey where both are zero did not test paging), `pageWindowMs` (the engine's share), `pagePrepareMs` and `pageApplyMs` (the
app's share, preparation and main-thread commit), and three counts. Two must stay
at zero for paging to be invisible: `edgeStopCount` (the list rested on its
oldest row with more history behind it) and `edgeReachedCount` (a page landed
after the reader had already reached the old edge). The third, `runwayKeptCount`
(a page landed with rows still to spare before the old edge), counts the pages
that landed in time and is expected to be positive on any fling that paged. The paging
metric set carries no `PowerMetric`: on a Pixel 9 Pro XL the power rails were
sampled anywhere between 0 and 52 times across identical 13-second journeys, and
Macrobenchmark drops an iteration with no samples from the results wholesale.
Read energy from the retained `.perfetto-trace` files when rails were sampled,
compare a paging journey against the same fling inside an already-loaded window
so paging is charged only for what it adds to drawing, and never across devices.

Because that merge rule also hides every iteration a missing label touches, read
the per-iteration numbers from the traces. Set `RUN_DIR` to the benchmark run
directory printed by the runner under `benchmark/build/outputs/manual/`.

```bash
PAGING_REPORT_PYTHON=~/.venvs/perfetto/bin/python \
  scripts/run-paging-trace-report.sh "$RUN_DIR"
```

`scripts/paging_trace_report.py` (needs the `perfetto` Python package) prints one
row per iteration — pages crossed, window/prepare/apply sums and maxima, the
three edge counts, Choreographer frame P50/P90/P99/max and the count over 32 ms,
main-thread running time — followed by per-journey medians. The script also
writes `paging-report.jsonl` in the run directory.

Both scroll benchmarks report frame timing, a `journeyDurationMs` trace section,
and peak process memory for the measured window: `memoryHeapSizeKb`,
`memoryRssAnonKb`, and `memoryGpuKb`. Read the memory values as a budget rather
than a target — decoded avatars, group images, and attachment buffers all grow
while a long list scrolls, and a jump there with unchanged frame timing points
at cache sizing rather than at rendering. Compare against the same fixture on
the same device; the absolute values are not portable across devices.

Invite acceptance consumes its fixture, so collect a ten-sample handoff set by
running this command once for each of ten distinct prepared invitations and
aggregate their `journeyDurationMs` values. Never reuse a consumed invite.

`StartupBenchmark` reports `timeToInitialDisplayMs` and frame timing with no
compilation and with the packaged Baseline Profile. `GroupFlowsBenchmark`
reports `journeyDurationMs`, frame timing, and a Perfetto trace for group open →
members visible, group creation → conversation ready, and invite acceptance →
conversation ready.

`StartupBenchmark` also reports one trace section per bootstrap stage, so a
regression names the stage that moved instead of only the total:
`client-construction`, `privacy-runtime-configuration`, `marmot-start`,
`notification-platform-setup`, `notification-privacy-setup`, `account-refresh`,
`account-activation`, `draft-reconciliation`, and
`external-signer-registration`. Each is the summed time inside that stage for
the iteration, so a bootstrap that retried counts every attempt.

The underlying slices are named `WhiteNoise.startup.<stage>`; search the
Perfetto slice table for `WhiteNoise.startup.` to see them beside the
`WhiteNoise.marmot.*` bridge slices below. They are emitted only while a trace
is active, and a section name is one of the fixed stage constants — never an
account, group, or message identifier.

`package-replacement-startup.json` is a separate one-shot device journey. Its
`timeToFirstComposeUiMs` is the conservative later value of Android's Activity
launch time and the monotonic system-splash handoff; this prevents Application
startup before the app trace exists from disappearing from the result.
`timeToReadyMs` is the first locally authoritative chat-list frame measured by
the process-local `app_start` trace. Schema 2 also records
`timeToReadyUpperBoundMs`, the sum of that trace duration and Activity launch
time. This deliberately counts their overlapping work twice so pre-AppState
launch work cannot escape the local-frame budget. The measured trace duration
and conservative upper bound are separate fields; compare like for like when
calibrating `acceptance.localFrameBudgetMs`. A recovery screen never qualifies
as a successful local frame. The UI's 15-second recovery deadline is a
presentation limit, not a performance acceptance budget. Do not
substitute emulator output for the named physical-device evidence required by
the startup issue.

The same traces include async `WhiteNoise.marmot.*` slices for the awaited MDK
calls in create, invite, accept, member-roster refresh, and admin flows. In
Perfetto, search the slice table for `WhiteNoise.marmot.` to separate bridge
time from Compose and coroutine scheduling time. For an ad-hoc 30-second capture
outside Macrobenchmark, start this command and perform one flow before it ends:

```bash
adb shell perfetto -o /data/misc/perfetto-traces/whitenoise-groups.perfetto-trace \
  -t 30s -a dev.ipf.whitenoise.android.dev sched freq idle am wm gfx view binder_driver
adb pull /data/misc/perfetto-traces/whitenoise-groups.perfetto-trace .
```

Trace section names contain only operation names, never account, group, member,
message, or relay identifiers.

The state-preserving script copies results and `.perfetto-trace` files under:

```text
benchmark/build/outputs/manual/<UTC timestamp>/
```

`./gradlew :benchmark:connectedCheck` remains available for an emulator or CI
device. Supplying `groupName` is required for authenticated group tests; group
creation and invite acceptance also require their explicit arguments. Tests
whose fixture or mutation argument is missing are reported as skipped. On a
physical device, pass the leave-APKs-installed property shown above; prefer the
state-preserving script for a local fixture because it also restores the debug
APK in place.

### AMOLED Group Details scroll comparison

`GroupDetailsScrollTimingDeviceTest` feeds a 200-member synthetic roster to
Group Details and scrolls the overview in the real activity. It reports the
window's frame durations and missed deadlines. The benchmark app is
non-debuggable and unminified. Report the numbers as a matched benchmark-build
comparison.

In hosted build jobs, assemble the app and test pair with
`./gradlew -I scripts/group-details-scroll-timing.init.gradle :app:assembleDevZapstoreBenchmarkRelease :app:assembleDevZapstoreBenchmarkReleaseAndroidTest`.
For the comparison, use an empty install on a disposable emulator, with system
animations enabled. Install each verified pair in place with `adb -s SERIAL install -r APK`.
Use `adb -s SERIAL shell cmd package compile -m speed -f dev.ipf.whitenoise.android.dev`
after each install. Test baseline, candidate, candidate, baseline on the same
emulator. The test rejects populated installs and runs its own warmup swipes.

```sh
adb -s SERIAL shell am instrument -w -r \
  -e class dev.ipf.whitenoise.android.ui.group.GroupDetailsScrollTimingDeviceTest \
  dev.ipf.whitenoise.android.dev.test/androidx.test.runner.AndroidJUnitRunner
```

Retain the `group_details_timing` and `group_details_frame_samples_*` status rows
for each revision. Direct instrumentation retains the dev test install.


## Generate and package the Baseline Profile

`BaselineProfileGenerator` collects on the
[prepared device](#prepare-a-physical-device-fixture), whose `GROUP_NAME`
conversation must hold enough history to scroll several screens. Open the fixture
chat list with a downloaded group picture among its first rows and let the
picture load. Cold-launch the app again to let it build the startup pack from
the saved picture before generating the profile. The generator checks that a
cold launch restores a group picture from the pack.
Only cold launch-to-surface rules (populated startup to the
chat list and a cold share to the recipient picker) enter the Startup Profile.
Chat open, conversation scroll, member roster and warm share delivery remain in
the Baseline Profile so they cannot crowd startup code out of the primary DEX,
which R8 lays out from the Startup Profile alone. Their Baseline Profile rules
may still carry the `S` flag, because each journey begins with a cold launch;
R8 ignores that flag in the Baseline Profile. The Startup Profile also keeps the
`P`-only rules the startup journeys' own dumps contain.

ART compiles only `H` (hot) methods ahead of time. A journey dump marks most of
the methods it ran only `S` or `P`, and those still start interpreted and wait
for the JIT. After generating, mark every Baseline Profile method hot;
`scripts/verify-generated-profiles.sh` fails CI on a method rule without `H`:

```bash
./gradlew :app:generateBaselineProfile \
  -Pandroid.injected.androidTest.leaveApksInstalledAfterRun=true \
  -Pandroid.testInstrumentationRunnerArguments.groupName="$GROUP_NAME"
python3 scripts/merge-baseline-profiles.py --hot-methods \
  app/src/main/generated/baselineProfiles/baseline-prof.txt \
  app/src/main/generated/baselineProfiles/baseline-prof.txt
```

`app/src/main/baseline-prof.txt` holds a few hand-written rules that the build
merges with the generated profile. A generated rule names one exact signature,
so it stops matching when a function gains or loses a parameter, and ART ignores
it without a warning. The chat screen's functions change often, so these rules
cover its packages by name instead. `*` covers one package and leaves out its
subpackages, which need their own line. Update a rule when its package moves or
is renamed. `scripts/baseline_profile_drift.py` fails CI when a rule here
matches no method in the APK or has no `H` flag. That check needs an APK, so it
runs only in builds that make one. Its unit tests run on every pull request and
fail when a rule's package has no Kotlin file. Add a rule only when traces show
the package running interpreted, because every method it compiles makes the
installed app larger.

Device limits found while regenerating (2026-11-01):

- GrapheneOS leaves `dalvik.vm.usejitprofiles` unset and blocks kernel tracing,
  so profile dumps come back empty ("Generated Profile is empty") and
  Macrobenchmark cannot record its Perfetto metrics there. Generate on a stock
  device or an emulator, and measure on a stock physical device.
- On a device with a second user, the AGP runner fails with `Invalid userId -2`
  and copies empty profiles into the source set. Run the generator class
  directly instead. `adb shell` hands the device one command line, so quote it
  on the host and quote the group name again inside it (a name containing a
  single quote needs escaping):

  ```bash
  adb shell "am instrument -w -r --user 0 \
    -e class dev.ipf.whitenoise.android.benchmark.BaselineProfileGenerator \
    -e groupName '$GROUP_NAME' -e androidx.benchmark.enabledRules BaselineProfile \
    dev.ipf.whitenoise.android.benchmark/androidx.test.runner.AndroidJUnitRunner"
  ```

  `BaselineProfileRule` names each dump after the test class and method, for
  example `BaselineProfileGenerator_generateStartup-startup-prof.txt`, and writes
  a timestamped copy beside it. Pull the four untimestamped files and merge them
  with `scripts/merge-baseline-profiles.py`, which keeps each rule identity once
  with its `H`, `S` and `P` flags combined. The Startup Profile is the union of
  the two startup journeys' files, the Baseline Profile the union of all four:

  ```bash
  dir=/sdcard/Android/media/dev.ipf.whitenoise.android.benchmark
  for f in $(adb shell "ls $dir/BaselineProfileGenerator_*-prof.txt"); do adb pull "$f" .; done
  python3 scripts/merge-baseline-profiles.py \
    app/src/main/generated/baselineProfiles/startup-prof.txt \
    BaselineProfileGenerator_generateStartup-startup-prof.txt \
    BaselineProfileGenerator_generateInboundShareStartup-startup-prof.txt
  python3 scripts/merge-baseline-profiles.py --hot-methods \
    app/src/main/generated/baselineProfiles/baseline-prof.txt BaselineProfileGenerator_*-prof.txt
  ```

  Record the SHA-256 of each pulled file with the provenance so the merge can be
  checked.

  The four journeys miss paths that earlier captures recorded, such as
  backgrounding the app or dictation. Before replacing the committed files, keep
  every old rule that still resolves against the rebuilt `benchmarkRelease` APK
  (a method rule needs its exact method in the APK's DEX, a class rule its class)
  and pass those rules to the `baseline-prof.txt` merge with the new dumps,
  including the merged `startup-prof.txt` so it stays a subset. Keep
  `startup-prof.txt` to the two fresh startup dumps when carrying older startup
  rules would spread startup classes across additional DEX files (retained old
  rules still stay compiled ahead of time in `baseline-prof.txt`). Drop old rules
  that no longer resolve.

The generated profile is merged into and committed from
`app/src/main/generated/baselineProfiles/`. It is consumed by every supported
release variant and by `benchmarkRelease`; generation does not run implicitly
during ordinary release assembly. The plugin wires the merged-into-main profile
only into shipping variants, so `app/build.gradle.kts` adds it to the
`benchmarkRelease` source set explicitly. Before that wiring (2026-11-03),
`benchmarkRelease` packaged only the library rules, and "Baseline Profile"
Macrobenchmark results measured none of the app's own profile. The leave-APKs-installed property prevents AGP teardown from removing
the authenticated target. After collection, replace the profileable variant
with the normal dev build in place—never uninstall first:

```bash
./gradlew :app:installDevZapstoreDebug
```

Build a release-like APK and verify its compiled profile assets:

```bash
./gradlew :app:assembleDevZapstoreBenchmarkRelease
bash scripts/verify-baseline-profile.sh \
  app/build/outputs/apk/devZapstore/benchmarkRelease/app-dev-zapstore-universal-benchmarkRelease.apk
```

Pass the merged text profile as a second argument to also require every rule
identity of the committed Baseline Profile in it, which the compiled assets alone
cannot show (CI does this for
`devZapstoreBenchmarkRelease` and the shipping R8 APKs). Both arguments must come from the same assemble:
running only the merge task leaves an older APK beside a newer text profile, and
the check would vouch for an APK it did not inspect.

```bash
bash scripts/verify-baseline-profile.sh \
  app/build/outputs/apk/devZapstore/benchmarkRelease/app-dev-zapstore-universal-benchmarkRelease.apk \
  app/build/intermediates/merged_art_profile/devZapstoreBenchmarkRelease/mergeDevZapstoreBenchmarkReleaseArtProfile/baseline-prof.txt
```

The verifier uses `apkanalyzer` when available and falls back to the ZIP table.
For a signed staging/production APK, pass that APK path to the same script.

Run `bash scripts/verify-generated-profiles.sh` before committing to confirm the
Startup Profile stays a strict subset of the Baseline Profile.

Each regenerated profile commit or PR records its provenance:

- source revision: full commit SHA the profileable target was built from, and a
  ref that still reaches it if its branch is squash-merged (`refs/pull/<n>/head`);
- MarmotKit version from `app/src/main/marmotkit/MARMOT_VERSION`, since native
  binding classes are part of the profiled code;
- fixture: `GROUP_NAME`'s member count and approximate message count, plus the
  account's chat count, never identities or message content;
- device: model, build fingerprint and API level;
- toolchain: AGP, Kotlin, AndroidX Benchmark and UiAutomator versions from
  `gradle/libs.versions.toml`, plus the JDK;
- the exact generation and merge commands, the SHA-256 of each per-journey file,
  and the startup and baseline rule counts that `verify-generated-profiles.sh`
  prints;
- matched before/after release-like `StartupBenchmark` and
  `ConversationScrollBenchmark` results comparing `develop`'s profiles against
  the regenerated profiles on the same device and source commit, along with the
  D8 startup DEX layout count (`classes.dex, classes2.dex`, etc.).

Review and regenerate the profiles when a change substantially reworks a covered
hot path: startup through the chat list, inbound share routing or the recipient
picker, conversation open, transcript rendering or scrolling, or the member
roster. Also regenerate after a MarmotKit, Compose or AGP upgrade that changes
those paths, and add a generator journey when a new hot path deserves coverage.
Profile age alone does not justify regeneration, but drift does. Rules name methods
by exact signature, and Compose appends a hash of the parameter types to a
composable that takes inline-class parameters (`ComposerBar-uw92nbY`), so a
parameter change renames the method and its rule stops matching. ART ignores
such rules and runs that code interpreted. CI's `Check Baseline Profile drift`
step runs `scripts/baseline_profile_drift.py` on `devZapstoreBenchmarkRelease`
and reports how many of the app's method rules (excluding `$$ExternalSynthetic`
lambdas) name no method in it. Above 10% the nightly and dispatched runs fail
and pull requests, merge groups and pushes warn: once develop crosses the limit,
failing every pull request would block unrelated work until someone regenerates
on a prepared device. A failed nightly drift check means the profiles need
regenerating. When the check cannot read the APK or the profile, it fails on
every event and writes no summary:

```bash
python3 scripts/baseline_profile_drift.py \
  --apk app/build/outputs/apk/devZapstore/benchmarkRelease/app-dev-zapstore-universal-benchmarkRelease.apk
```

Compare matching release-like runs of `StartupBenchmark` and
`ConversationScrollBenchmark` with and without the update, and report neutral or
adverse results as well.

### Compile at install

Release and `benchmarkRelease` APKs carry the compiled profile twice:

- `assets/dexopt/baseline.prof` (plus `.profm`): AndroidX ProfileInstaller
  applies it after the app starts. Android compiles the app later in a
  background job.
- `assets/art-profile/baseline.prof`: the Android installer reads it and
  compiles the app during installation. Only a direct install on the emulator
  was measured. Installs from Zapstore and the in-app updater should benefit
  too, but they have not been measured.

Android 15's ART installer code reads `assets/art-profile/baseline.prof`, and
newer ART code checks for Android 15 or later. Android 14's ART source has no
code that reads this path, so older versions rely on the first file. On an
Android 15 emulator (Google APIs image), the install state was `speed-profile`
with the second file and `verify` without it. We have not measured this on
GrapheneOS, which leaves `dalvik.vm.usejitprofiles` unset (see the device limits
above). Do not assume a gain there.

`gradle/install-profile.gradle` adds the second file. It copies the Android 12+
profile that the Android Gradle plugin writes from the final DEX files. The Play
bundle omits it because Google Play delivers its own profile.
`nonMinifiedRelease` omits it because profile collection must start uncompiled.

Android ignores the file without an error if the format is wrong or DEX
checksums do not match. `scripts/verify-baseline-profile.sh` fails on a missing
file, wrong format, damaged or incomplete profile data, or checksum mismatch.
It reads every class and method record, so data that Android cannot use also
fails. The records must also match `assets/dexopt/baseline.prof`, which the build
writes from the same rules, so a profile that lost some of them fails too. A
record missing from both files passes that comparison. The check therefore also
requires `MainActivity` and one of its hot methods, so an APK that carries only
library rules fails. Pass the merged text profile to check every committed rule.
CI runs it on the shipping R8 APKs. `scripts/release.sh` runs it on every
release APK it selects for staging and production. The other APKs from the same
build contain the same DEX files and assets.

`./gradlew check` also runs release unit tests, which now need the compiled
profile, so a clean `check` runs the R8 optimizer. `just lint` and `just test`
avoid that.

### Load screen classes in the background

Android loads each class the first time code uses it. The first chat opened
after a start needs about 2,000 classes. Loading them on the main thread took
about half the time of that frame on an emulator.

`ScreenClassPreloader` loads and initializes classes from the Baseline Profile
on one background-priority thread. It runs once per process, on the first start
of the main activity or the camera activity. The widget setup screen does not
start it. Preloading starts when the app opens rather than after the first chat
list, because waiting for the idle list measured no better on the emulator and
leaves an early tap unprepared. When the user leaves the app after the work
starts, the rest of the work ends permanently for that process. The class being
loaded finishes. The remaining work does not run even if the user returns while
that class is still loading. Before reading the list and before each class,
`ScreenClassPreloader` checks whether to stop. A rotation does not stop it.
Preloading also ends without a crash when the process runs out of memory (a
`VirtualMachineError`). The app starts normally if the thread cannot be created.
If Android refuses the low priority, nothing is loaded. Any other failure skips
only that class. On low-RAM devices `ScreenClassPreloader` does not start a
thread. A process started by a push, a tile, a receiver, or a widget loads
nothing until one of these two activities starts. The notification profile tile
opens the main activity to ask for the app lock, so preloading starts then too.

It calls `Class.forName(name, true, loader)` to load, link, verify, and
initialize each class, so the main thread has nothing left to do for it. Loading
without linking and initializing saved clearly less of the first chat's frame on
an emulator.

Initializing a class runs its static initializer, so the class list leaves out
every class that has or inherits one from the app or its libraries. It also
leaves out every class that inherits from an Android class, whose initializer is
unknown at build time and could depend on the main thread. Parents from `java.*`
are allowed. Their initializers are part of the platform and not in the APK, so
the build cannot read them. They cannot call app code. No code from the app or
its libraries runs on the background thread. About 8,200 of the profile's 11,100
classes remain. The main thread loads and initializes the
others at first use, as before.

`gradle/screen-classes.gradle` writes `assets/screen-classes.txt` for every
`release` variant from the profile that R8 has rewritten to the final class
names. It reads class parents and static initializers from the DEX files of the
same build to filter the profile. There is no hand-kept list: a class joins the
list when it is in the generated profile and passes the filter. Debug,
`benchmarkRelease`, and `nonMinifiedRelease` builds start the thread. It finds
no list and ends, so a macrobenchmark does not measure this effect.
`scripts/verify-baseline-profile.sh` recomputes the same list from the finished
APK. It fails an R8 build when `assets/screen-classes.txt` is missing, differs,
or names a class that could run code from the app or its libraries.

## Compose compiler reports

Generate the same optimized staging report that CI uploads:

```bash
./gradlew :app:compileStagingZapstoreReleaseKotlin \
  -Pwhitenoise.enableComposeCompilerReports=true
```

Outputs land in `app/build/compose-metrics/` and
`app/build/compose-reports/`. CI publishes them as the
`compose-compiler-reports` artifact for 14 days. The job runs on eligible
`develop` and `master` pushes, nightly runs, and manual dispatch.

## DEX method-size budgets

With every compiler filter that apps get, ART compiles a method only when its
`code_item` has at most 10,000 instruction code units (16 bits each):
`kDefaultHugeMethodThreshold` in AOSP `art/compiler/driver/compiler_options.h`,
checked by `HGraphBuilder::SkipCompilation`. ART also refuses any method with
16,383 or more registers (`UINT16_MAX / 4` in `Compiler::IsPathologicalCase`).
Both dex2oat and the JIT skip such methods, so they always run in the
interpreter. Earlier versions of this page gave only the second limit and
applied it to instructions too. As a result, `ConversationScreen` was over the
real limit and was interpreted at every recomposition until it was split again.
Earlier splits covered `ConversationScreen` in
[#3238](https://github.com/marmot-protocol/whitenoise-android/pull/3238) and
`MessageBubble` in
[#3234](https://github.com/marmot-protocol/whitenoise-android/pull/3234).

`scripts/dex_method_budget.py` reads the DEX already packaged in an APK and
never builds anything. It reports each method's `insns_size` and
`registers_size`, names residual methods through the R8 mapping from the same
build (eliding inlined and synthesized frames, as retrace does), and records the
source commit, APK and DEX SHA-256s, mapping `pg_map_id`, compiler and AGP
versions and CI run. The mapping's `pg_map_id` must equal the one R8 wrote into
every DEX, so a map from another build fails. When AGP's `output-metadata.json`
sits beside the APK, its `variantName` must match `--variant` and it must list
the APK; without that file the report records the variant as unchecked. Budgets live in
`config/dex-method-budgets.json`; each entry's `basis` records the commit,
artifact and largest sizes it was reviewed against.

| Variant | Measured in | Compiler | Budget (code units / registers) | On violation |
| --- | --- | --- | ---: | --- |
| `productionZapstoreRelease` | Android CI `build-contracts` phase of the same name, and Android Release Runtime Verify, API 36 lane | R8 full mode, obfuscated | 10,000 / 13,106 | Fails the required check in a merge group or full-matrix PR, and the release-runtime lane after ART verification |
| `stagingZapstoreRelease` | Android CI `build-contracts` phase of the same name, and Android Release Runtime Verify, the shipping ARM64 APK in the Android 17 lane | R8 full mode, obfuscated | 10,000 / 13,106 | Fails the required check in a merge group or full-matrix PR, and the release-runtime lane after ART verification |
| `devZapstoreBenchmarkRelease` | Android CI baseline phase, the universal APK the Baseline Profile check reads | D8 only, unminified | 10,000 / 16,382 | Warning annotation only |

The assumptions behind each budget:

- **The shipping instruction budget is ART's limit.** Both shipping variants set
  the instruction budget to 10,000, matching ART's limit because the largest
  methods are close to it: `ComposerPill` has 9,737 code units and
  `ConversationScreen` has about 9,400. A method over the instruction budget
  would be interpreted. The registers budget stays 13,106, which is below ART's
  limit of 16,382 registers. A method over only that budget can still be
  compiled. A registers budget failure asks for a split or a reviewed budget.
  Only obfuscated R8 output with its own mapping is accepted. Each budget is
  enforced in two places:
  - **The required check blocks the merge.** Android CI's `build-contracts` job
    has one phase per shipping variant. Each phase builds the unsigned x86_64
    APK, whose DEX every ABI ships, and runs the budget without
    `continue-on-error`. These phases run in every merge group and on
    full-matrix pull requests, so a Kotlin-only pull request that pushes a
    method over budget is ejected from the queue. Before this gate, only the
    release-runtime lanes measured, so
    [#3828](https://github.com/marmot-protocol/whitenoise-android/pull/3828)
    merged `ConversationScreen` at 13,668 code units and
    [#3925](https://github.com/marmot-protocol/whitenoise-android/pull/3925)
    split it again.
  - **Release runtime keeps measuring after merge.** Its budget step runs
    before the emulator but continues on error, so ART verification still
    runs, and the lane's last step then fails. These lanes run on release-input
    pull requests, `master` pushes, the merge queue, tags and nightly, and they
    are not required checks.

  To see a size before queueing, add the `ci:full` label and re-run the pull
  request's Android CI, or dispatch `android-release-runtime.yml` on the
  branch. The two variants are measured separately because production enables
  fewer debug-only code paths (`ENABLE_LOCAL_PERFORMANCE_DIAGNOSTICS` is false).
  In the last recorded builds, the largest method was `ComposerPill` at 9,737
  code units in both. Play builds are not budgeted.
- **`benchmarkRelease` is plain D8 output.** This build type skips R8, so it
  keeps source names, has no mapping, and its large composables are 30-40%
  larger than in shipping builds. Its sizes never stand in for shipping sizes,
  and the script refuses to apply a shipping budget to it. Its budget is ART's
  limit too: a method above it is interpreted in macrobenchmarks while the
  shipping build compiles it. A violation or input error adds only a warning
  annotation and never blocks a merge. At `8342b52`, `ConversationScreen` had
  15,767 code units in this build, so the warning is expected until the large
  composables are split further. The budget cannot be raised; the remedy is
  splitting the method.
- **The limits are ART's as of AOSP main on 2026-12-28.** Re-check them when a
  new ART release changes the compiler. The parser accepts DEX versions 035-040
  and fails on any other, including the DEX 041 container format.

When a budget fails, the log names the source method, its residual identity and
DEX file, and its size against the budget. The JSON and Markdown reports are in
the lane's report artifact (`dex-method-budget-<variant>` for the Android CI
phases, `dex-method-budget-benchmark` for the benchmark check). Split the method
using the patterns from the PRs above. The instruction budget cannot be raised,
because ART will not compile a larger method. A register budget below ART's limit
can be raised as a reviewed change. After a split, record the new measurement in
`basis`. Moving code into another composable or a `remember`ed holder class
shrinks the method. Each `remember` call and each lambda that captures state
adds code units to the screen itself, so one holder for several values is
smaller than separate `remember` calls.

Measure an APK locally (omit `--mapping` for `devZapstoreBenchmarkRelease`):

```bash
python3 scripts/dex_method_budget.py \
  --apk app/build/outputs/apk/stagingZapstore/release/<arm64-v8a APK> \
  --mapping app/build/outputs/mapping/stagingZapstoreRelease/mapping.txt \
  --variant stagingZapstoreRelease \
  --source-sha "$(git rev-parse HEAD)" \
  --report-dir build/dex-method-budget
```

Exit status 1 is a budget violation; 2 is a missing, malformed or mismatched
input.

## PR measurement table

Use one physical device and unchanged fixture for both runs. Report medians and
the benchmark JSON artifact, and link the relevant traces.

| Journey | No compilation median | Baseline Profile median | Delta |
| --- | ---: | ---: | ---: |
| Cold startup → initial display | _ms_ | _ms_ | _%_ |
| Open group → members visible | _ms_ | _ms_ | _%_ |

The mention benchmark retains a three-second collection tail after visible read completion so Compose animation and highlight spans can finish. This is not a completion assertion or a latency budget: the report still rejects missing, unfinished, ambiguous or stale landings. Qualified mention frame metrics use tap-to-landing, excluding the highlight and collection tail; `journey_ms` includes collection time.

## Chat-list scroll avatars

Once the chat list has prepared a row's stored picture, the row draws it on the first frame it is
visible, however fast the list moves. A fling that reaches a row before then, such as one right
after a cold start, can still show a placeholder there for a few frames. The shared avatar cache keeps decodes of up to 512 px and fits about sixteen of them,
so scrolling a longer list evicts pictures it is about to show again. Chat rows therefore also
read `ChatRowAvatarPixels`, an in-memory tier of square row-sized copies (52 dp, about 137 px
on a Pixel 6a), cropped to the centre as rows draw them. Its budget is the smaller of 20 MiB and one twelfth of the heap, enough for every row
of an ordinary list. It uses the shared cache's stored keys and follows its lifecycle: a
clear or an account retirement there drops the same entries here, a memory trim trims both
tiers, each to its own target in its own recency order, and a fill that started before a clear
or trim is rejected. Images are never recycled, because a row may still
draw one.

While the chat list is started, one worker per list keeps that tier filled with up to three
fills at once, so reads and decodes for different rows overlap. The viewport does not cancel
a fill: whenever a fill finishes or the window moves, each free slot takes the nearest row
still missing in the latest window, visible rows first, then two rows in the scroll direction for each row behind, up to eight rows fewer
than the budget holds, and the worker parks once they are all held until the window moves. A row with nothing to show is
retried when the rows change or avatar loading recovers. It reads the shared
cache, then the account's display copy on disk. Only rows within twelve rows of the viewport in
that order, counting rows without a picture, go on to MDK's stored bytes through the usual
abandonable local decode, which also writes the display copy for the next start. A direct-chat
row showing the other person's picture gets a copy too, but only once a decode has shown the
picture is still: an animated picture plays only from its stored bytes, so it keeps no copy and
decodes from MDK again after a cold start. A row whose decode was deferred and that later filled
reads its copy after an eviction instead of waiting for the viewport again. Each new group picture starts its own sandboxed
decoder (about 0.5 s on a Pixel), so a long list would otherwise start hundreds of them after a
cold start. A farther row with no copy in memory or on disk waits until the viewport comes
near it, and can show late once the first time a fling reaches it. It never
acquires a missing picture; rows still request those when they are visible. Rows read the tier
synchronously when they compose, including rows the list composes ahead of the viewport, and
adopt pixels the worker publishes while they wait. The copy only covers frames until the row's
own load brings the full decode, which a visible row still runs as before, so the conversation
header and other surfaces opened from the row find full pixels in the shared cache. A row-sized
copy never stands in for them (`ChatRowAvatarFullPixelsTest`).

`ChatListScrollAvatarCoverageTest` scrolls through the real chat list once so every row
decodes, then drags and flings it with every MDK read held and the display copies on disk
retired, and checks each visible
row frame for that row's own colour, including rows dimmed by the list's edge fade. A row
counts from the frame 24 px of it are on screen, when its avatar first shows through the edge
fade. Each row's picture has its own hue, and `distinctRowColors` checks that no row's colour
passes for another's. The fixture turns off pull-to-unread so swipes back past the top do not
hide the rows. With
`AVATAR_SCROLL_EVAL=1` the same class runs longer measurement scenarios over 120 rows and
writes placeholder row-frame counts to `app/build/avatar-eval/`.

## Presentation cache trim policy

`WhiteNoiseApplication.onTrimMemory` handles Android's supported visibility
signals without initializing an unused app state. UI_HIDDEN (20 and intermediate
levels below 40) trims each image-cache tier to half its configured capacity,
decoded attachment thumbnails to half their floor, and drops in-memory attachment
bytes, which the encrypted disk cache or MarmotKit's retained copy still holds.
BACKGROUND (40+) releases its expendable references. On API 33 and earlier,
running pressure at 5–14 uses the half-budget target and 15–19 uses zero.
On API 34+, those retired running-pressure signals are ignored. This follows
[Android's callback contract](https://developer.android.com/reference/android/content/ComponentCallbacks2).
No `onLowMemory` dependency, extra lifecycle observer or forced GC is required.

Targets are based on capacity, not current occupancy, so repeating a hidden
callback does not keep halving a warm cache. These are one-shot trims: admitted
work may finish and publish through its original account fence, and subsequent
inserts retain their normal bounded budget. Trimming does not restart acquisition
or cancel its existing shared request. Existing displayed bitmap/source references
remain valid; no shared bitmap is recycled. Mounted kept cards hold their thumbnail
keys against trim only, so a later unrelated cache publication cannot blank them.
Explicit removal/account teardown still wins over those holds, and disposal releases
the exact hold. Held pixels can keep occupancy above a trim target, while normal
insertion capacity stays bounded. Cache-only avatar eviction does not publish a
picture-change signal that would overwrite a launcher shortcut with initials.
Later shortcut refreshes also distinguish a missing cache entry from a changed
selection: the launcher stores only an opaque picture-selection digest alongside
its existing icon. A still-selected owning source that missed before any
available fallback, and a current privacy epoch, permit an icon-omitting update.
An actual clear/replacement, account/cache lifetime change or privacy transition
cannot retain the old photo. Changes to a lower-priority public fallback do not
revoke an unchanged private-photo selection. No extra decoded-pixel store is
introduced. A confirmed cache miss for a previously available attachment
settles as NotRetained, which permits an explicit retry but does not issue a new
automatic-download demand; an inconclusive probe keeps its prior state.

The coordinated image tiers are L1 attachment bytes/thumbnails, profile/banner
pixels, row-sized chat-list avatars and profile animation sources, encrypted-group pixels/sources, public JPEG
pixels and GIPHY bytes. Durable L2/native media, upload/retry payloads, account
lifetimes, decoder workers, failure cooldowns, playback and small metadata caches
are outside this expendable image-retention policy. Avatar eviction counters
include trim removals; byte totals describe retained references, not measured RSS.

Use STB-006 for the controlled return workload. Unit/Compose regressions check
exact retained bytes, idempotence, shared-request counts, durable disk retention
and displayed-pixel/account isolation. They do not measure device RSS, GPU frames
or establish an existing OOM. Record those runtime measurements separately before
claiming the corresponding performance qualification. The hosted
`AvatarCacheScrollDeviceTest.presentationTrimAndWarmReturnCounters` records the
existing cache, frame and process-memory counters on the same synthetic scroll
workload around repeated application callbacks. Its raw PSS/heap samples are
measurements, not a forced-GC estimate or a guaranteed process-memory reduction.

## Display-thumbnail diagnostics

`adb shell setprop log.tag.DisplayThumbnailStats DEBUG` enables fixed `HIT`, `MISS`, `WRITE_ATTEMPT`, `ORIGINAL_MATERIALIZE` and `ORIGINAL_CHUNK` log categories. Restore the prior tag setting after qualification. Logging is disabled at the default INFO threshold and contains no identities, locators, media or sizes. Chunk markers count actual binding invocations, including failed calls. Materialization and write markers count attempts. These counters distinguish avoided original reads from a warm memory cache on release-like builds, including devices without ftrace support. The original-read path uses its existing bridge call without a new timing span.

Encrypted display-cache identities are reconciled against batched native transfer snapshots after bootstrap and on a foreground return more than 15 minutes after the last complete pass, and by the existing hourly background maintenance. Android scheduling can delay background work. The pinned runtime has no global media-removal event; [mdk#3491](https://github.com/marmot-protocol/mdk/issues/3491) proposes one, which would replace this polling. Local and received deletion events also request targeted cache eviction. MDK supplies removal decisions. A removal state removes the original and its derivatives. Any other state without a retained body removes only the derivatives, unless this device still holds its own original. Reconciliation preserves failed native reads and keeps already-painted memory pixels within their existing presentation lifetime.
