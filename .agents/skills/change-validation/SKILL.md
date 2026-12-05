---
name: change-validation
description: Choose and report White Noise Android verification for a specific change. Use for code, documentation, resources, screenshots, dependencies and candidate devices. Use pr-review for independent review of a pull request.
---

# Verify a change

Identify the changed behavior, real entry point, current base and candidate commit. Read the
[CI request policy](../../../docs/ci-request-policy.md) for exact-head checks, test selection, retries and previews.
Run applicable non-compiling preflight such as patch whitespace and checked links. Hosted CI runs compilation,
tests, lint and APK builds. Record the actual classifier result, applicable tooling and documentation validators,
and required aggregate even for docs-only changes. Regular allowlisted guidance can qualify as docs-only. Skill
files, symlink adapters and workflows use the classifier's conservative path.

Load the policy for the part of the change that needs it.

- Bug fixes use a [registered invariant or supported exemption](../../../docs/invariant-gates.md).
- User-visible behavior uses [permanent manual scenario and source fragments](../../../docs/manual-release-testing/README.md).
  Rendering changes also use [screenshot coverage](../../../README.md#screenshot-tests). Commit intentional
  baseline updates and verify both distributions. English changes need [every shipped locale](../../../docs/translating.md#keep-shipped-locales-current).
- Native artifacts follow the [MarmotKit guide](../../../docs/updating-marmotkit.md). Dependency changes use the
  [dependency security guide](../../../docs/dependency-security.md).

Before asking for a preview, verify that the exact candidate needs device evidence and check for an existing run.
Use the current [pinned request and signed APK checks](../../../docs/ci-request-policy.md#request-preview-apks-when-needed).
The workflow accepts a reviewed branch in this repository. For a fork, share the PR link and exact head with a
maintainer for an internal candidate decision. For an eligible PR, include the expected workflow revision when
handing off dispatch. Before a human handoff, record the populated upgrade and retained-data cold restart on the
exact signed APK, then record the feature checks.

Batch known fixes. Preserve matching active runs and repeat failed jobs only when there is evidence of a transient
runner problem. Report what passed at the reviewed revision and any unverified acceptance conditions. Full
integration requires evidence matching the current base and separate merge authorization.
