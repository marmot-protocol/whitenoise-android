---
name: review-feedback
description: Answer review findings on your own White Noise Android pull request. Verify each finding, fix or decline it with evidence, reply, and apply the reviewer's prevention prompt. Use when a PR you author has new reviews, threads or comments. To review someone else's PR, use pr-review.
---

# Answer review feedback

1. Collect every unresolved thread, review-body finding and comment at the
   current head, from humans and bots.
2. Check each finding against the current code. A finding is fixed only when
   the head shows it.
3. Decline a finding only with evidence: a source trace, a test, or a
   maintainer decision. "Out of scope" names the issue that tracks it.
4. Apply the prevention prompt. Add the rule, test or check in this PR when it
   fits the PR's scope. Otherwise open an issue and link it in your reply.
5. Batch the fixes and prevention changes into one push and follow the
   [CI request policy](../../../docs/ci-request-policy.md).
6. Reply in each thread with the commit SHA or the reason, then resolve it.
   Resolve only after your reply is posted. Answer findings from review
   bodies and comments in one PR comment.
7. Ask the reviewer for a follow-up review once every finding has an answer.
