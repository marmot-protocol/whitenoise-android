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
The root guide shrank from 8,594 to 8,540 bytes. The results support retaining the fork handoff and the
small task index. They leave the broader cost and discovery effects open.

## Maintenance

Run the tooling validator for metadata, adapters, and local links in the guidance entry points and skill
bodies. Repeat the affected cases when changing guidance or adapters. Recheck the startup catalog after
a tool upgrade and keep raw traces out of the repository.
