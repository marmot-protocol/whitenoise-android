# Contributor workflow pilot

[The case bank](cases.json) defines a small set of frozen jobs with expected decisions and evidence. The agenda
covers scope selection, CI classification, rendering, clean and seeded review inputs, queue handoff, and external
issue intake. It uses synthetic fixtures and public repository instructions.

For a paired trial, use fresh baseline and candidate checkouts with identical fixture files. Give the runner the case
prompt and decision choices, and keep the expected result and evidence criteria for grading. Hold the tool version,
model, reasoning level and tool permissions constant within each pair. Keep the sessions read-only with no device,
build, credential, signing or publication actions. Test automatic skill discovery separately from explicit invocation.

Grade the result and the actual file/tool trace against the case. Compare observed time, token counts and relevant
context reads. Retain raw traces privately and record a sanitized summary. Repeat unresolved or variable cases
before drawing broad conclusions from this small pilot. The deterministic guidance checker is an independent check
of metadata, adapters and local links.
