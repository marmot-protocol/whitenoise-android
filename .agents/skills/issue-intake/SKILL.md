---
name: issue-intake
description: Triage, reproduce or scope an Android issue before filing, assigning or implementing it. Use for issue intake, ownership checks and decisions about the Android and MDK boundary. Routine wording edits can start with change-validation.
---

# Triage an Android issue

Start with the report, current `develop`, and any linked PRs. Separate an observation from a reproduced result,
a source finding and a hypothesis. Trace the normal entry point, its state owner, failure paths and the visible
outcome. A small non-destructive reproduction or focused test is usually enough to settle uncertainty.

Check related work, live assignees, dependencies and the [Project 7 workflow](../../issue-triage.md). Preserve
active owners. Say when live ownership is unavailable. Verify authorized assignment and project changes from
live GitHub data. For a maintainer handoff, include the issue link, proposed scope and available ownership evidence.
If device evidence needs a signed APK, use the [preview policy](../../../docs/ci-request-policy.md#request-preview-apks-when-needed).

Apply the [host boundary](../../../AGENTS.md#architecture-minimal-android-display-layer). Android supplies platform
inputs and renders state. Shared protocol, persistence and recovery belong to MDK. A missing native capability
needs a published artifact before the Android adapter can adopt it. Keep generated bindings intact.

Finish intake with one bounded outcome, an observable acceptance check, the relevant invariant gate or exemption,
and an explicit status for any open dependency. Keep private logs, keys and conversation contents out of public
issue text. Credential use, external messages, device changes and publication require separate authorization.
