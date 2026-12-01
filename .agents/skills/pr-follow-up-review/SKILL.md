---
name: pr-follow-up-review
description: Review only the commits pushed to a White Noise Android pull request since an earlier review, and report the status of every earlier finding. Use when a PR already has a review from anyone. For a first review, use pr-review.
---

# Follow-up review

AGENTS.md says not to review code another review already covered. A follow-up
covers the commits since the last review and keeps earlier findings visible
until they are resolved.

1. Find the latest review that covers commits: its author is neither the PR's
   author nor a bot, its body is not empty, and it names the commits it
   covered, as the metadata table does. GitHub lists every thread reply as an
   empty `COMMENTED` review, so a review's `commit_id` alone proves nothing.
   Take `<last reviewed>..<head>` from that review, and add any earlier PR
   commit that no qualifying review covered. If no review qualifies, run
   pr-review on the full diff.
2. If a force push removed that commit, compare the old and new series with
   `git range-diff` and review only what changed. If nothing can be compared,
   review the full diff and say why.
3. List the earlier findings from every reviewer, both inline and in review
   bodies, including reviews that cover no commits, such as bots. Give each
   one a status at this head:
   - **Fixed:** cite the commit and the line or test that fixes it.
   - **Still open:** carry it forward unchanged.
   - **Declined:** link the author's reason, then accept it or explain the
     remaining impact.
   - **Withdrawn:** say what disproved it.
4. Review the new commits with pr-review steps 4 to 10. Include unchanged code
   only where the new commits change its behavior. For a commit that only
   merges or rebases onto the base, check the conflict resolutions and any base
   change to code the PR calls, without re-reviewing the rest of the base.
5. Post with the [review format](../pr-review/references/review-format.md).
   Set **Commits covered** to `<last reviewed>..<head>`. Include a prevention
   prompt only for new findings. Approve once no blocking finding remains.
