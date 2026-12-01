# Review format

## Metadata table

Start every review body with this table.

| Review metadata | Value |
| --- | --- |
| Reviewed at (UTC) | `2026-12-01T12:00:00Z` |
| Commit reviewed | full head SHA |
| Commits covered | `<merge base>..<head>`, or `<last reviewed>..<head>` on a follow-up |
| Model | exact model ID, for example `claude-opus-5-5` |
| Effort | reasoning effort, for example `xhigh`; see below |
| Recommended action | **Merge**, **Request changes** or **Comment** |

Use the model ID the runtime reports, not a product name or alias. When the
runtime does not expose the effort, the person who ran the agent states it.
Write `Not exposed by runtime` only when nobody can.

## Body

1. Verdict in one or two sentences.
2. **What I verified at this head:** the claims you checked and how, such as
   a source trace, a focused test or a CI job.
3. **Blocking** and **Non-blocking** findings, one line each, linking to the
   inline comment that holds the evidence.
4. On a follow-up, the status of each earlier finding (see pr-follow-up-review).
5. On someone else's PR with findings, the prevention prompt below.

## Prevention prompt

End a review of someone else's PR with a prompt the author can give their own
agent. For each finding, it asks for the change that would have prevented the
defect, not only the fix for this PR: an AGENTS.md or guide rule, a test, a
lint or CI check, or a type that makes the mistake impossible. Prefer an
automated check over a rule. Skip findings that are one-off slips.

````markdown
<details><summary>Prompt to prevent these findings</summary>

```text
In whitenoise-android, add guards so these review findings cannot recur:
1. <finding>: <root cause>. Add <test, check or rule> in <file or guide> that
   fails when <condition>.
2. ...
Keep each guard as narrow as the root cause. Do not rewrite unrelated code.
```

</details>
````
