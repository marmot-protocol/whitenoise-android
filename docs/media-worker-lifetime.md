# Still-image worker lifetime

Production installation uses domain-bound worker generations (#3373). Their
amended acceptance and measured budget were accepted on #3373 on 2 November 2026. The facade keeps one process-owned
`IsolatedMediaTransport` across clear, install and account reset, so a held
generation survives facade replacement.
Each session has its own source access, refusal ledger and epoch; the ledger
holds its own lock, as every domain lane checks and records refusals at once. No in-process
decoding fallback exists. [Media containment](media-containment.md#domain-bound-worker-generations)
states the contract; this page records the owner, deadline and test boundaries.

## Owner and ordering

`MediaWorkerPool` owns generations, `IsolatedMediaTransport` owns requests.
The transport reads each request's `MediaTrustDomain` from `MediaTrustScope`
on the calling thread, before any thread hop. One request per domain is
admitted at a time; Unique requests share one lane. An admitted request claims
its worker before creating any descriptor, so waiting requests hold none. A claim for a domain takes
that domain's idle generation, waiting for a retired one's Binder death first,
or binds a clean connected spare or a fresh binding to the domain for life,
evicting the least recently used idle domain through its death when every slot
is taken. A Unique claim also waits for the previous Unique generation's death.
The parent registers its exact death recipient before admitting input and
output descriptors. After dispatch it warms a spare. A terminal reply revokes
that request's reply capability. A domain's generation then returns to its
domain and the pixels are copied; a Unique generation is sent RETIRE and the
parent waits for its Binder death before reading shared pixels. A revoked or
failed reply retires the generation; the next claim still enforces its death.
A dispatched request without a valid result quarantines its source content for the
existing 60-second cooldown, unless the caller was interrupted or the session
was reset, or its reply deadline ran out after waiting for a worker had used
more than two of its eight seconds, leaving the worker less than its own
six-second watchdog. A domain's generation is replaced after 64 inputs and
retired after 30 seconds idle.

Binding, reply and death share one eight-second host deadline after the
existing provider-staging phase, separate from the eight-second admission wait.
The worker keeps its six-second watchdog. RETIRE acknowledgements,
disconnection callbacks, null bindings, unbind requests and expired deadlines
never reopen admission. A worker alive 250 ms after RETIRE is unbound so
Android stops it, on the pool's own timer when no request is waiting; that call
is an escalation, not a witness. A binding Android
reports dead or null before it connects is released at once: it never held
input. An accepted startup that reports nothing keeps its slot; Android's start
timeout normally reports that binding dead, which releases it, and a late
connection becomes a clean spare. A claim waits at most one second on a
starting spare while a slot is free. Live generations never exceed three.

A session reset captures the generations that predate it, revokes the pending
reply and retires them, clean spares included; a generation started for the new
session is never swept up by a slow old-source close. A request admitted before
reset may transfer its descriptors; its result is discarded. A file decoder is
bound to the session it was taken in, before its caller opens the file, so a
file opened across a reset is refused before it claims a worker. Standalone close is
terminal: it retires every generation and unbinds each connected one at once.
An accepted binding that never connected stays bound until Android reports it
dead, normally at its start timeout, or a late connection arrives; the callback
thread is released once the last generation is gone. Animation and platform
audio/video keep their own owners.

## Output and threat boundary

The existing extent checks, shared-memory mapping and copy into a parent-owned
bitmap remain the output path. For a Unique input the death barrier precedes
that copy; a domain's own worker may still write its domain's pixels while they
are copied. The bitmap supplies bounded private bytes to downstream code, which
treats every pixel value as hostile.

A Binder death witness identifies the hosting process. Forked descendants and
process-group cleanup remain outside that witness. A compromised descendant
could retain a writable mapping during the copy; pixel atomicity and authenticity
are outside this contract. The copied bitmap remains private after the copy.
Android service isolation, descriptor bounds and permission checks remain
required.

## Validation

`MediaWorkerGenerationTest` and `MediaBindingRecoveryTest` drive the real
transport and pool through controlled callbacks: per-request retirement,
distinct generations, late and revoked replies, refused and throwing binds,
startup timeout and late connection, death/close and reset races, a worker that
ignores RETIRE, spare bounds and fail-closed replacement.
`MediaWorkerDomainTest` adds domains: a generation never serves another domain,
even with more concurrent domains than slots; same-domain reuse; cross-domain
admission while another domain's request is in flight, with only requests that
hold a worker holding descriptors however many domains wait; eviction only
through the victim's death; failure retirement and quarantine per domain; the
input cap and idle timeout; account reset; Unique staying single-use; and
failing requests in four domains at once keeping every quarantine entry, its
bound and no exception. `MediaFileDecodeTest` adds a file the app already holds: it is
digested before admission, so its quarantine follows its content across file names, and opened
read-only only once its request holds a worker. `MediaRefusalLedgerTest` hammers the session's refusal
ledger from eight threads; without its lock it throws.
`PictureDomainCoverageTest` and `PictureDomainMappingTest` check that every
production picture names its domain, that only member-pinned bytes reach a
conversation's worker and that only `OutgoingDraftRegistry`, the draft policy,
makes an outgoing domain; `PhotoEditorDomainTest`, `PhotoDraftStagerTest` and
`PhotoEditorCommitterTest` check that every decode of a draft's picks, edited,
staged or recovered, runs in its draft's shared outgoing worker and never
another draft's, also under concurrency. `OutgoingDraftsTest` checks the draft
policy: a draft's picks share it, a send or an empty composer ends it, a pick
made during a send starts the next one, a pick keeps its draft for its late work
after it left, and an ended draft retires once its sends have ended and its
picks have left the composer. `PhotoDraftStagerTest` checks that staging keeps
its pick's draft when the composer changes while the source is being read.
`ResumedCollectionDraftTest` stages the same document in a populated composer
and a resumed collection and checks that they decode in separate drafts while
the composer's draft goes on unchanged. `SharedOutgoingWorkerTest`
drives that through the controller and the draft state on an isolated test lane:
removing one pick keeps the draft's worker, while an emptied draft's worker
retires and the next draft's pick reaches a fresh one, and a pick made during a
send never reaches the sent draft's worker, which retires after its send;
`ConversationMediaSendReconciliationIntegrationTest` that the just-sent poster
decodes in the domain its attachment carries, its sent draft's. `MediaWorkerDomainTest`
adds a ten-draft concurrency canary and parallel eviction for several new
domains at once. `MediaClaimDeadlineTest` checks that a missed deadline after a
long wait for a worker quarantines nothing, while the same miss without that
wait still does. Those JVM fixtures exercise owner ordering only.

`IsolatedMediaDecoderDeviceTest` supplies the operating-system evidence on a
real device. A debug worker-state canary shows source A's retained digest and
duplicated descriptor are absent from source B's worker, and A's process is
gone (`ps`). Each input's DECODE is sent only after its predecessor's Binder
death, recorded by an independent witness. Debug fixtures that ignore RETIRE,
after a reply or while abandoned mid-request, hold the next input until Android
stops them, and an abandoned one is stopped well before its own watchdog even
when no request follows. Android records those exits as `isolated not needed`,
not as a self-exit.
`MediaWorkerDomainDeviceTest` uses the same canary across domains: a
conversation's later input lands in the worker holding its earlier input's
state, and another conversation's input lands in a different process holding
none of it. Its draft case shows two picks of one draft sharing one outgoing
process, a second conversation's draft never reaching it, and no other domain
sharing it. These cases ran on API 30 and API 36 emulators and run in the hosted
API 34 pull-request lane. Its successive-draft case, added later and run in that
lane, follows production's draft policy on real workers: an emptied draft's pick
is absent from the next draft's process, a pick made during a send starts a fresh
process while the sent pick's thumbnail stays in its own, and the next draft's
later pick reaches only that draft's process. MED-031 and MED-032 keep their image,
account-switching and format checks.