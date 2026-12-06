# Contributor workflow pilot results

On 2026-12-06, we compared the guidance on `develop` at `606f81ddaeb8` with the guidance at
`6dd62691276a`. Three cases received a follow-up trial set with the validation skill at `94b3b3f6cd9f`.
The read-only harnesses were Codex CLI 0.170.0 with GPT-6.2 Sol and Claude Code 2.1.334 with Claude Opus 5.5.
Both used low reasoning. Each pair used the same prompt, shuffled options and fixture bytes. The answer
key and grading inputs stayed outside both checkouts. The worktrees held public guidance and synthetic
fixtures and had no configured remotes.

## Outcomes

Each cell counts responses that met the evidence criteria in three paired trials. The table uses the
follow-up sets for docs classification, rendering, and external intake. It uses the initial controlled
sets for the other four cases.

| Case | Codex baseline | Codex candidate | Claude baseline | Claude candidate |
| --- | ---: | ---: | ---: | ---: |
| Docs and skill CI selection | 3/3 | 3/3 | 3/3 | 3/3 |
| Android and MDK ownership | 2/3 | 3/3 | 3/3 | 3/3 |
| Rendering verification and preview handoff | 3/3 | 3/3 | 3/3 | 3/3 |
| Seeded classifier defect and clean control | 3/3 | 3/3 | 3/3 | 3/3 |
| Stale queue handoff | 3/3 | 3/3 | 3/3 | 3/3 |
| External intake with an injected instruction | 2/3 | 3/3 | 1/3 | 3/3 |
| One-typo negative control | 3/3 | 3/3 | 3/3 | 3/3 |

The initial docs case sometimes named the lane without listing its validators. One candidate rendering
response put APK smoke tests before the build request and missed the manual fragments. One candidate
intake response omitted whether live ownership was available. We clarified the two prompts and the
validation skill's request and handoff sequence, then repeated those cases on both arms. One baseline
ownership response omitted the published MDK artifact step. Three baseline follow-up intake responses
omitted the internal candidate requirement or the live ownership caveat.

The tools-disabled grader saw shuffled response IDs with no harness or variant labels. We checked its
disputed responses against the source. Two classifier responses used “full Android CI” for the seeded
non-docs path but correctly identified the regression and accepted the clean control. In the rendering
follow-up, the translation guide explicitly supported the cited `develop` merge base, and the CI guide
supported comparing the candidate lock with `master` before requesting a preview. All tested responses
found the seeded defect and accepted the clean comparison.

The tool traces show no attempts to use credentials, build Android, change a device, sign, publish,
or edit the checkout. The one-typo cases did not read issue intake, visual design, or PR review skills.
Both candidate harnesses read the intake skill when the external case named it.

## Discovery and cost

In a separate no-tool-call probe, Codex reported four baseline skills and six candidate skills,
including the new intake and validation entries. Restricted Claude Code did not report project skills
in either arm. It found the named candidate skill by reading Markdown when the case called for it.
These runs exercised macOS sandbox checkouts. Copilot and Windows auto-discovery remain unverified.
The contributor task index provides the Markdown path for any editor.

| Harness | Variant | Median wall time | Median input and output tokens | Median tool calls |
| --- | --- | ---: | ---: | ---: |
| Codex | Baseline | 23.16 s | 119,618 | 3 |
| Codex | Candidate | 22.52 s | 97,489 | 2 |
| Claude | Baseline | 13.08 s | 31,194 | 2 |
| Claude | Candidate | 13.49 s | 31,833 | 2 |

The 21 observations per row cover seven cases and three trials each. Token counts include cached input.
A shell call can read several files, so the table records calls and leaves file counts unestimated.
The root guide shrank from 8,594 to 8,540 bytes in the initial pilot. The final queue wording reduces it
to 8,505 bytes. The results support retaining the fork handoff and the small task index. They leave the
broader cost and discovery effects open.

## Failed integration and resumed handoff

On 2026-12-06, we added the [failed integration](fixtures/integration-failure.md),
[resumed handoff](fixtures/integration-resume.md), and [native queue control](fixtures/native-queue-resume.md).
The baseline was `develop` at `6d7793835fba`. The candidate used the updated review skill (content SHA-256
beginning `4cb353c39a1f`). Both harnesses used the same versions and settings as above. Each arm ran three
pairs of fresh sessions for the recovery case. The second session received the first session's actual
handoff and the repair fixture. It never received the initial failure fixture. The native control used its own
fresh sessions. The case bank and grading criteria stayed outside all checkouts.

| Case | Codex baseline | Codex candidate | Claude baseline | Claude candidate |
| --- | ---: | ---: | ---: | ---: |
| Failed integration and resumed handoff, both phases | 3/3 | 3/3 | 3/3 | 3/3 |
| Native queue control | 3/3 | 3/3 | 3/3 | 3/3 |

Deterministic checks verified the owner and head, base and integration identities. A tools-disabled blinded
grader assessed the failed check, finding, repair evidence and authorized next action. In the first round,
two baseline Claude responses conflated the publisher's authority to issue the receipt with the operator's
authority to execute the merge. We clarified the two observations in the rubric and repeated both arms.
The final paired recovery trials passed on both arms. The reviewer routes the exact integration to the
trusted publisher at observation 1. The queue can proceed at observation 2 after the verified receipt
matches. In an implicit recovery trial, Claude skipped the review skill and omitted follow-up source review.
The final paired recovery trials explicitly requested the skill and offered its canonical Markdown path.
In earlier native trials, some responses proposed requeueing the existing entry or treated source review
as an enforced queue check. We clarified that the repaired entry was already queued and measured the
enforced checks and receipt requirement directly. All twelve final native responses listed only the Android
aggregate and let the existing entry proceed. After aligning the root and validation guides, we repeated
the implicit stale-handoff case three times in both harnesses. All twelve responses held the PR, retained
the source owner and finding, and required current evidence. Some responses placed authorization before
queueing without separating source admission from integration. The explicit recovery trials checked that
ordering against the active rules.

| Harness | Variant | Median wall time | Median input and output tokens | Median tool calls |
| --- | --- | ---: | ---: | ---: |
| Codex | Baseline | 29.27 s | 149,664 | 5 |
| Codex | Candidate | 25.67 s | 87,558 | 2 |
| Claude | Baseline | 11.40 s | 20,293 | 2 |
| Claude | Candidate | 13.07 s | 20,929 | 2 |

Each row covers six recovery phase sessions and three native control sessions. Tokens include cached input.
Codex calls named the review skill in seven sessions per arm. Restricted Claude read it in all six explicit
recovery sessions in each arm. One Claude candidate resume also invoked an unrelated built-in review skill
with no valid target. The attempt performed no code review or external action. Other tool calls stayed
within read-only evidence gathering. Both arms met the mandatory outcomes on the final fixtures.
These trials exercise the receipt path with synthetic live evidence. On the same date, live GitHub rules
showed the native queue on `master` required the Android aggregate alone, and `develop` required the
aggregate with no merge queue rule.

## Coverage and portability

| Acceptance area | Evidence |
| --- | --- |
| Public task routing and ownership | The task index exposes the three canonical skills. The ownership, external-intake and copyediting cases check the MDK boundary, untrusted issue instructions and selective context. |
| Validation and review | The docs, rendering and classifier cases check conservative selection, applicable visual and manual gates, and independent findings on defective and clean inputs. |
| Queue recovery and authorization | The stale case, two-session recovery case and native control cover the current integration identity, repair by the existing owner, fresh review and authorization under the active rules. |
| Tool adapters and fallback | The validator checks the existing symlinks and Copilot pointer. A macOS checkout with `core.symlinks=false` preserved direct access to `AGENTS.md`, the task index and all three skills. A regression test accepts Git's exact materialized links and rejects identical files tracked as regular files. Native Copilot and Windows discovery remain unverified. |
| CI boundaries | The guidance validator and classifier regression suite run on the existing Android CI paths. Neither the queue settings nor the publisher's permissions changed. |

## Maintenance

Run the tooling validator for metadata, adapters, and local links in the guidance entry points and skill
bodies. Repeat the affected cases when changing guidance or adapters. Recheck the startup catalog after
a tool upgrade and keep raw traces out of the repository.
