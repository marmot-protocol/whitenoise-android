---
name: change-validation
description: Choose and report White Noise Android verification for a specific change. Use for code, documentation, resources, screenshots, dependencies and candidate devices. Use pr-review for independent review of a pull request.
---

# Verify a change

Identify the changed behavior, real entry point, current base and candidate commit. Read the
[CI request policy](../../../docs/ci-request-policy.md) for exact-head checks, test selection, retries and previews.
Before a `develop` PR is ready for review, run `just precommit` and the tests affected by the change. Record commands
and results in the PR, and use exact-head hosted CI for tests that require it. Keep the existing device and
release qualification gates. Record the actual classifier result, applicable tooling and documentation
validators, and required aggregate even for docs-only changes. Regular allowlisted guidance can qualify as
docs-only. Skill files, symlink adapters and workflows use the classifier's conservative path.

Load the policy for the part of the change that needs it.

- When adding a `scripts/test_*.py` suite, wire it into a workflow step and check the registration
  before pushing with `python3 -m unittest scripts.test_tooling_tests_are_wired`.
- Check the workflow path filter and `@PullRequestDeviceSmoke` selection for changed `androidTest` cases.
  For cases the PR run omits, dispatch `android-instrumented.yml` on the branch or use the case's dedicated
  fixture if the connected suite excludes it. Cite each result at the head before marking the PR ready.
- When a shared test fixture changes, run every test class that uses it, found by searching for its name.
- Bug fixes use a [registered invariant or supported exemption](../../../docs/invariant-gates.md).
- Update the [permanent manual scenario and source fragments](../../../docs/manual-release-testing/README.md) for user-visible behavior.
  Rendering changes also use [screenshot coverage](../../../README.md#screenshot-tests). Commit intentional
  baseline updates and verify both distributions. English changes need [every shipped locale](../../../docs/translating.md#keep-shipped-locales-current).
  When shortening a translation for large text, check that it still conveys the English meaning
  and meets the expectations in the corresponding manual test case.
- Native artifacts follow the [MarmotKit guide](../../../docs/updating-marmotkit.md). Dependency changes use the
  [dependency security guide](../../../docs/dependency-security.md).

Request a preview only when the exact candidate needs device evidence and an existing signed APK cannot cover it.
Follow the [pinned request policy](../../../docs/ci-request-policy.md#request-preview-apks-when-needed). For an
eligible PR, provide the reviewed head and expected workflow revision. For a fork, share the PR link and exact
head with a maintainer so they can decide whether to prepare a reviewed branch in this repository.
After the APK is built and signed, record the populated upgrade and retained-data cold restart before sharing it
with a human tester. Record the feature checks separately.

Batch known fixes. Preserve matching active runs and repeat failed jobs only when there is evidence of a transient
runner problem. Report what passed at the reviewed revision and any unverified acceptance conditions. For queued
PRs, verify full integration of the reviewed head and current base. Verify separate authorization when the live
rules require it.
