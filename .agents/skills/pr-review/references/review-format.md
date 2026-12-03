# Review format

## Metadata table

Start every review body with this table.

| Review metadata | Value |
| --- | --- |
| Reviewed at (UTC) | `2026-12-01T12:00:00Z` |
| Commit reviewed | full head SHA |
| Commits covered | every commit this review read; see pr-review's Post section |
| Models | each model that read this head, with its effort, for example `claude-opus-5-5` (`xhigh`) |
| Recommended action | **Merge**, **Request changes** or **Comment** |

List one entry per reviewer seat. Use the model ID the runtime reports, not a
product name or alias. When the runtime does not expose the effort, the person
who ran the agent states it. Write `Not exposed by runtime` only when nobody can.

## Body

1. Verdict in one or two sentences.
2. **What I verified at this head:** the claims you checked and how, such as
   a source trace, a focused test or a CI job.
3. **Blocking** and **Non-blocking** findings, one line each, naming the file
   and line of the inline comment that holds the evidence. GitHub assigns
   inline comment URLs only after the review posts. A finding with no diff
   line, such as the PR description or a missing file, keeps its evidence in
   the body.
4. On a follow-up, the status of each earlier finding.
5. On someone else's PR with findings, the prevention prompt below.

## Prevention prompt

End a review of someone else's PR with a prompt the author can give their own
agent. For each finding that a rule, test or check could have prevented, it asks for
that change, not only the fix for this PR: an AGENTS.md or guide rule, a test,
a lint or CI check, or a type that makes the mistake impossible. Prefer an
automated check over a rule. Leave out one-off slips that no guard would catch.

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
