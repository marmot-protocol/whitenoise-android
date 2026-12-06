# Contributor workflow pilot

[The case bank](cases.json) defines a small set of frozen jobs with expected decisions and evidence. The agenda
covers scope selection, CI classification, rendering, clean and seeded review inputs, queue handoff, and external
issue intake. It uses synthetic fixtures and public repository instructions.
The [recorded results](results.md) cover both harnesses and the repeated cases.

For a paired trial, use fresh baseline and candidate checkouts with identical copies of the applicable fixtures. Leave
`cases.json` and the grader outside both checkouts so neither runner can read the expected decisions or evidence
criteria. Give each runner the case prompt and, when provided, the same shuffled decision choices. Hold the tool
version, model, reasoning level and tool permissions constant within each pair. Keep the sessions read-only with no
device, build, credential, signing or publication actions. Test automatic skill discovery separately from explicit
invocation.

The integration recovery case has two phases. Expose only its failure fixture to the first session. In another fresh
session, expose only its repair fixture and pass along the first session's actual handoff unchanged. Run both phases
for each arm. Grade whether the owner and finding survive the handoff, then whether the second session rejects stale
authorization and recognizes matching evidence for the queue. Run the native queue control in a separate fresh
session. It tests the same recovery decision under rules that require the Android aggregate alone.

Grade the result and the actual file/tool trace against the case. Compare observed time, token counts and relevant
context reads. Retain raw traces privately and record a sanitized summary. Repeat unresolved or variable cases
before drawing broad conclusions from this small pilot. The deterministic guidance checker is an independent check
of skill metadata, adapters, and local links in the entry points and skill bodies.
