# CI request policy

This policy applies to contributors and coding agents. Reduce unnecessary
requests while preserving exact-head/current-base validation and testing gates.

## Submit coherent candidates

- Finish currently actionable edits and review fixes within the same owned scope
  before one signed candidate push. Several local commits can travel together.
  Preserve separate issue/PR owners and keep unrelated work separate.
- Run the [local precommit gate](#local-precommit-gate) before a `develop` PR is
  ready for review. Ordinary `develop` PRs run compilation and static checks and the full suite
  runs after merge. Visual and risky changes have additional
  [PR checks](#queue-gated-pr-feedback-and-full-integration).
  Preview APK builds require a separate request. Regenerate scoped screenshot
  baselines locally when CI cannot produce them.
- Reuse passing results only for the matching revision and applicable base.
  A new candidate needs fresh validation. Do not make empty commits to start CI.
- Preserve an existing matching queued/running run. Retry only failed jobs for a
  diagnosed transient infrastructure failure; fix deterministic failures first.
  Do not continually refresh every PR against moving master or cancel active
  publishers. Retain the current-base readiness and merge requirements.

## Local precommit gate

Run `just precommit` against the candidate before opening a ready-for-review
`develop` PR or marking a draft ready.
The command requires Python 3.10 or later and a local `origin/develop` reference.
It checks diff whitespace, source and function size, and the manual release guide.
If `python3` on your path is older, `uv run --no-project --python 3.12 just precommit`
selects a supported version.

If the candidate changes `AppDestinations.kt` or `config/maestro-screen-coverage.json`,
the command also checks that every route has named test cases. That check needs PyYAML.
Without it, run
`uv run --no-project --python 3.12 --with pyyaml==6.0.3 just precommit`.

Before pushing a change to a call listed in
`config/detekt/detekt-type-resolved-baseline.xml`, or one that adds or edits a
`CancellationException` catch in a suspend function, run
`./gradlew :app:detektDevZapstoreDebug`. `just precommit` does not run it.
The baseline matches the call text, including its arguments. If a call changes,
verify that its owner still closes the resource before replacing the old ID.
Keep one entry per finding.

For behavior changes, run the affected tests. Pass named JVM tests to the recipe
or run the focused command for the affected tooling or test suite. The Gradle
recipe uses Zapstore by default and supports Play explicitly. Scoped JVM runs
enable Roborazzi verification. Use the [hosted Roborazzi check](../README.md#screenshot-tests)
as the reference for screenshot baselines.

```sh
just precommit ChatFolderRulesTest
WHITENOISE_PRECOMMIT_DISTRIBUTION=Play just precommit ChatFolderRulesTest
```

For checks that need the full core matrix, use `ci:full` on the draft and verify
that the applicable jobs passed on its exact head before marking it ready.
Instrumented, release-runtime and reproducibility checks follow their existing
manual and ready-for-review workflows. Verify any required results before merge.
Record the commands and results in the PR's Verification section, along with
the run link for any checks done on GitHub. Refresh the evidence if the candidate
changes.

## Request preview APKs when needed

Pushing a PR does not automatically build previews. When debugging or required
human/device testing needs the current candidate, first look for existing trusted
artifacts for that exact head and a matching active request. One request builds
the stable (update-compatible) channel only; add `-f include_isolated=true`
to also publish and link a signed side-by-side APK:

```sh
gh workflow run android-pr-apk.yml --repo marmot-protocol/whitenoise-android \
  --ref master -f pr_number=NUMBER \
  -f expected_head=REVIEWED_PR_SHA -f expected_workflow_sha=REVIEWED_MASTER_SHA
```

Use both full commit SHAs for a reviewed candidate. If the workflow reports that
either revision moved, review the current revision before requesting the preview
again. The [preview resolver shell contract](../.github/scripts/test-pr-preview-contract.sh)
covers matching, moved and partial pins, plus legacy requests.

Use an authenticated GitHub CLI with workflow dispatch access and read the candidate from live GitHub state.
Dispatch from `master` (`--ref master`), the only builder ref the publisher accepts. The preview builder accepts
open PRs with branches in this repository. Contributors can give a maintainer the PR number, exact candidate
head and reviewed workflow revision. For a fork PR, share the fork PR link and exact commit so the maintainer can
decide whether to prepare a reviewed internal candidate. The workflow records the internal PR and exact head
before any PR code runs. The trusted publisher signs, uploads and links candidates that match that record.

Play-flavor release packaging and minification are checked by the requested
preview build; core debug checks do not replace that coverage. For Play-specific
release packaging or shrinker changes, request the current-head previews before
readiness and inspect their build results.

The description's preview links belong only to their displayed source revision.
A new push makes an older preview unsuitable for current-head test proof. Verify
the full head/artifact provenance through the existing handoff before recording
human PASS. Missing current-head previews hold any required device/human gate;
they are not permission to use old APKs or build a substitute locally.

## Two smoke tests before a human handoff

Every candidate needs two separately recorded smoke results before its APK or
preview link is sent for human testing:

1. Upgrade the populated shared-preview fixture in place from a build using the
   current master MarmotKit artifact. Open the prepared account and synthetic
   history and verify that bootstrap completes without a migration error.
2. Fully stop the candidate process, launch it cold and verify the same retained
   account and history again. An installation-only check cannot pass either test.

Bind both results to the exact source and APK digest, baseline runtime, device
and observed ready state. Run the changed-feature assertions after these checks.
A clean or older-schema fixture does not cover the first smoke test. Before
requesting a stable preview, compare its complete MarmotKit lock with current
master and adopt the current artifact when they differ. Never clear storage,
alter migration records or lower the schema number to make a smoke test pass.
See `INT-010` in the combined manual checklist.

## Queue-gated PR feedback and full integration

Ordinary PRs into `develop` run repository contracts, ktlint, source-only
detekt, and Kotlin and Java compilation for both distributions' app, unit-test,
and instrumented-test sources. The existing per-flavor compile jobs also run
added or edited JVM test classes and require a passing result for each selected
class. Common tests run on both distributions, and flavor-specific tests run on
their own distribution. The Zapstore compile job also runs up to 25 unchanged
JVM test classes with the strongest link to the changed production Kotlin
(`app/src/main` and the Zapstore source set) and lists them in its log.
Unchanged classes may be skipped, but any failure fails the job. If the failing
test is already broken or flaky on `develop`, repair `develop` first. Only
`*ScreenshotTest.kt` files are excluded from this selection and left to the
screenshot precheck. Other test files that capture images (`captureRoboImage`)
can still be selected because many also contain behavior tests. The selection
reads only the diff and the source text, so it misses indirect breaks that the
full unit suite finds after merge. Shared test fixtures, deleted test sources
and test files whose classes cannot be identified select the full matrix. This
includes shared declarations removed by the PR and test classes referenced by
other source files. The full unit suite and Android lint also run after merge.
Shipping R8 builds run on full PRs and master merge groups. Docs-only changes
run the tooling and documentation checks. Set the repository variable
`ANDROID_DEVELOP_CI_MODE=full` to run the full matrix before merging every
`develop` PR. Clear it or set it to `compile` to restore the lighter policy.
Unrecognized values select full CI.

Changes to UI and widget sources, translation and share surfaces, notifications,
activity entry points, app resources, registered screenshot owners, or baseline
PNGs use the hosted screenshot precheck. For a
visual change outside these paths, add its screenshot baseline or request
`ci:full` and verify hosted goldens before merge. Build, dependency, native,
MarmotKit, workflow, device-test sources and unknown inputs keep the full PR matrix.

After each merge to `develop`, Android CI runs the full core matrix on that
commit. The separate **Supersede Android Develop CI** workflow checks the live
`develop` tip and cancels active Android CI push runs for its ancestors. It
rechecks the tip just before each cancellation. A stale event, missing evidence
or retry of an older workflow leaves the newest run alone. Nightly and manual
runs provide full verification independently.

Use the first attempt of scheduled runs to track the JVM suite's stability.
The read-only report lists failures, cancellations, later attempts and wall
time for the ten most recent scheduled runs. Set `--since` to the UTC merge
time of the fix being measured.

```sh
python3 -m scripts.report_android_ci_stability --baseline-run 47512895911
```

The historical 45.8-minute run was cancelled. The report computes deltas
between successful full first attempts. Record three consecutive full
first-attempt passes for issue #4910.

PRs that change the translation adapter, Binder definitions or the protected-span
device test also run **Android Offline Translation**. That workflow installs the
digest-pinned publisher build and language models on a dedicated emulator. Its
JUnit result must show that real translation ran and preserved the protected
spans. Dispatch it manually to qualify another revision.

Failed `develop` pushes and nightly runs share one open GitHub incident. The
repository variable `ANDROID_DEVELOP_CI_OWNER` defaults to `mubarakcoded`. That
owner triages the first failure and can reassign the incident once the cause is
known. Later failures add the run and the changes since the last passing ancestor
when available. Fix forward with fresh full CI when a verified repair can
land promptly. Otherwise open a revert PR. Close the incident after full CI passes
on the repaired `develop` commit. A new failure can reopen a closed incident
for the same commit.

Staging signing and Stable promotion require a successful full Android CI
result for the exact selected `develop` commit. A new Stable promotion must
use the release candidate's actual `develop` base. Production signing requires
the passing full Android CI result for the exact `master` release commit, which
can come from its merge group. A completed failure stops qualification until a
newer passing result replaces it. Starting or cancelling a retry does not clear
an earlier failure. A master push that reuses merge-group CI relies on that
merge group's original result. When no result is available, staging and
production wait up to one hour before the signing job starts.

After retargeting a PR, push a synchronization update or reopen it to trigger
Android CI. Verify the new base before merging.
The required Android CI workflow validates the Stable MarmotKit pin for
`master` PRs, merge groups, and branch pushes even when it can reuse a
result. The hosted production build checks the pin before accessing signing
secrets, and the local release script checks it before building production APKs.
A Stable pin uses a final `X.Y.Z` release and its matching Android
archive. Published RC pins are eligible for validation on `develop`.

The scheduled MarmotKit RC bump runs from `develop`, the default branch, and
prepares the next Android pin from its current checkout. It opens one draft PR
from `automation/marmotkit-rc-<version>` to `develop`. An open RC PR pauses
publication of another. Closing a PR retires its version even if its branch
is deleted. A newer RC uses its own branch and preserves any older branch
history. If a version branch exists without a PR, the run reports it for review.

Configure `MARMOTKIT_RC_BUMP_TOKEN` in the
[`marmotkit-rc-publish` environment](android-release-pipeline.md#github-environment-setup),
which allows only the `develop` branch. Use a dedicated bot user's fine-grained
token that can write Contents and Pull requests in this repository so the
automated PR triggers Android CI. Only the publisher job uses the token.
Review the release impact and, when the ZIP
does not declare features, record builder evidence in the draft description
before marking it ready.

On `master`, the smaller PR lane is enabled only when `ANDROID_CI_MODE` is
exactly `merge-queue`, after native queue rules, external integration authorization
and the existing source-owner repair loop are verified. Unset and unknown values
retain the prior `master` PR lanes. Merge admission requires separate live proof
of queue enforcement and authorization.

The screenshot precheck runs tooling, dependency/security contracts,
the loopback ZSP v2 publisher, ktlint/detekt and Kotlin/Java compilation of Zapstore and
Play main, unit-test and Android-test sources. Separate per-flavor runners use
one active Gradle worker and compile Kotlin in a single 7 GiB Gradle JVM.
Tooling owns benchmark source compilation in prechecks and benchmark assembly
in full runs.
In `precheck`, `full`, and `compile-pr` lanes, the isolated compile matrix
(`compile-tests`) compiles all three source sets (main, unit-test, and
Android-test) for both Zapstore and Play in the same Gradle JVM instead of
contending with Robolectric forks on shard 0. In `legacy-pr`, `compile-tests`
compiles all three source sets for Zapstore only, while `secondary-variant`
compiles and runs the Play flavor-sensitive path
(`:app:compileDevPlayDebugAndroidTestKotlin` and Play flavor-sensitive unit
tests). `compile-tests` passes the build-cache entries written or read
(`FROM-CACHE`) during compilation to that flavor's unit shards, which reuse them
instead of recompiling; prechecks pass only Zapstore's. In addition to targeted tests in the `develop` compile
jobs, PR prechecks, including drafts, run the six Zapstore unit shards with the golden-owning tests from
`config/screenshot-baseline-owners.txt`, along with
`InvariantGateRegistryTest` and `SourceFileSizeRatchetTest`.
`-Proborazzi.test.verify=true` makes screenshot mismatches fail the PR. The
`coverage` job then runs only its every-golden-compared check over those shards,
so a golden whose capturing test is missing from the registry also fails the PR.
They defer the remaining unit tests, Kover, Android lint, baseline packaging and
the separate Play parity job to integration CI. Complete suites remain the unit of
integration testing. Required source regressions and
baseline review still apply. Drafts have the same precheck cost and report under
the distinct draft aggregate context. The `master` queue requires ready PRs.

For saved-state bugs after Android stops the process, exercise restoration through the production route container with changed ancestor keys, or record a background process stop and same-task return.

Only non-schedule runs on `develop` and `master` (pushes and `workflow_dispatch`;
scheduled runs, PRs, and merge groups remain read-only) write Gradle home cache
entries. The writers are each `compile-tests` flavor (with `cache-cleanup: always`,
so unchanged Play main/test and both flavors' `androidTest` compile tasks can reuse
`FROM-CACHE` outputs when inputs match and the shared entry has not been evicted;
verified `master` push reuse skips `compile-tests` entirely), Zapstore unit shard 0
(a single writer across both flavors' shards), the `tooling` `build-contracts` phase
(with `cache-cleanup: always` so setup-gradle always prunes unused entries; the
read-only `contracts` phase runs the intentional negative Gradle fixtures,
`baseline` stays read-only, and the shipping phases never run on `develop` or
`master`), each `static-analysis` flavor, the Zapstore attachment fixture,
connected shard 0 and the Maestro runtime build. The other unit shards (including
Play shard 0), `build-contracts` `contracts`/`baseline`, `compose-compiler`,
`secondary-variant`, `coverage`, CodeQL, dependency submission, release
verification, staging APK, fuzz and release preparation jobs restore the newest
shared entry without saving.
Each writer adds a few hundred MB per push; fewer writers and guaranteed cleanup
keep shared generations within the repository's 10 GB cache limit so PR runs
still find them without eviction thrashing.

Every merge group, branch push, nightly and manual run uses the full core matrix:
both complete unit/golden suites and comparison evidence, current coverage gates,
both lint variants, compile/style/security/ZSP contracts and baseline
packaging. Merge groups and full-matrix pull requests also build both shipping
R8 variants, one `build-contracts` phase each, and fail on their post-R8 DEX
method budgets ([DEX method-size budgets](performance.md#dex-method-size-budgets)).
That is how the required check stops an over-budget method from merging.
The separate release-runtime workflow retains its own triggers.
Compose compiler reports run on eligible branch pushes, nightly and manual
dispatch. Merge groups do not use the PR documentation shortcut and never reuse a
result. A `master` push of the commit its merge group already validated can reuse
that result (see [Same-content reuse](#same-content-reuse)). Every `develop` push
runs its own validation.

A live `ci:full` label selects that same full core matrix on a PR, including a
draft. Changing a label does not start or cancel CI; request a fresh run with
GitHub’s Re-run all jobs after adding it. Reruns read labels from GitHub again
using the current observation. If that read fails where prechecks are enabled,
or any complete-diff evidence is missing, malformed or touches build,
dependency, native, workflow or unknown inputs, the PR also gets the full matrix.
Independent review/controller full-preflight holds persist after label removal;
verify their exact accepted run before admission.

Merge-group executions use distinct run IDs and disable cancellation.
PRs, `master` pushes, scheduled runs and manual runs retain same-event,
same-ref supersession. A merge-group
run stops at its first failed job, so the queue ejects that PR at once instead of
after the slowest job, and it also stops when the queue drops its group. The
`merge-group-fail-fast` job holds `actions: write` for that, runs no repository
code and is not one of the aggregate's needs; the aggregate still runs, sees the
cancelled jobs and fails.
Unit execution has a 30-minute step budget (clamped to a 43-minute pre-checkout job deadline) within the 48-minute job budget,
leaving time to retain failure reports and timing evidence. A timeout fails the gate; every retry requires a retained diagnosis.

The aggregate validates the explicit `compile-pr`, `precheck`, `full` or `legacy-pr` mode and
the complete expected job set. `legacy-pr` retains the earlier primary-flavor
suite; `full` identifies the complete two-flavor core matrix. Only
the named compile, precheck, docs, supplemental or legacy draft skips are accepted.
Queue core suite jobs must succeed; in a precheck the screenshot shards and the
golden check must succeed and Android lint and the secondary variant must skip.
A green `master` PR precheck admits source for integration. The `master` queue
requires successful current integration CI and independent authorization.
Queue activation, failure recovery and rollback are specified in the
[serial queue contract](android-serial-merge-queue.md#pr-precheck-activation).

## Same-content reuse

Identical content is validated once, in two places. A merge group never reuses a result.

- A **ready-for-review** run into `master` can reuse the draft result for the
  same base commit and tree. The run still starts to report the
  required check name for the ready head. A PR run that completes the precheck or full
  lane uploads a seven-day proof named `android-ci-attest-master-<base>-<lane>-<tree>`.
  The base is the checked-out merge commit's first parent. CI verifies the second
  parent against the event's PR head, then uses the first parent for classification,
  base-dependent tooling checks and the proof key. An unavailable diff disables
  proof publication and reuse.
  The tree is the checked-out commit's tree. `scripts/ci_reuse.py` looks up that base and tree
  (a full proof also satisfies a precheck request) and verifies the producing run through
  the Actions API. It must be a completed, successful run of this workflow from a PR in
  this repository with matching workflow and classification code. The aggregate's
  master-only upload must have returned and recorded the exact candidate artifact ID.
  The classifier and lookup run
  first in the job, in Python's isolated mode, before other PR-controlled code. A
  fork, an expired proof, a skipped run that merely reused another result and any API or
  parsing error select normal validation. A proof whose run executed different trusted
  CI code (the base moved the workflow or the reuse scripts since it started) is refused
  with its own reason in the job summary, so shadow reviews can count it. Writing and
  uploading a proof never fails the required check.
- A **master push** of the commit a merge group already validated, shown by that run's
  aggregate job having passed (the queue merges at that moment, before the run itself
  finishes), skips the suites. It keeps `tooling-contracts` (the source-bound manual
  testing guide), `build-contracts` (Gradle cache refresh and the optional Maestro APK),
  the Android lint jobs when an app source set changed since the last `master` push whose
  lint jobs completed (pushes are the only writers of the lint cache that PRs and merge
  groups restore, pushes cancel each other so the preceding push may never have finished
  its lint, and the unit suites are the expensive part that is skipped) and, for risky
  diffs, the Compose reports. A push
  that changes a cache input (Gradle
  files, the wrapper, lock files, the MarmotKit pin or the reuse code itself) validates
  fully so the master caches stay fresh. The nightly run refreshes the writers a reused
  push skips. This lookup uses no proof, only the merge group runs GitHub creates for the
  exact commit.

A proof still uses an artifact name that same-repository PR code, such as a build
script or a test, can choose. A proof therefore
only relieves the PR's own check. The merge queue re-runs the full matrix on every group,
and the aggregate rejects a reused PR result in a merge group even if the outputs claim
one. Reusing a PR result in the queue would need an attestation written by a workflow whose
code PRs cannot change.

The aggregate accepts skipped jobs only for a recorded reuse (`reuse` and `reuse_run`
outputs of the classifier job), only in the matching event, never for drafts or
documentation-only runs, and rejects every other skip. The repository variable
`ANDROID_CI_REUSE` selects the behavior: `enforce` reuses, unset or `shadow` only
reports what it would reuse in the job summary, and `off` disables reuse. Review the
shadow decisions of a few runs before setting `enforce`; setting `off` is the rollback.

## Documentation-only core validation

The core workflow always starts and reports the existing required check. Its
`changes` job examines the **whole PR diff**, with rename detection disabled.
A separate `tooling-contracts` job runs the non-Gradle tooling/metadata/manual-guide/
fuzz-policy validators after classification, alongside Android jobs, including
the preview security/update contracts. It does not delay Android job startup.
Only ordinary non-executable Markdown blobs in the named root guides or `docs/`
qualify. JSON inventories, source-tree Markdown, build/workflow inputs,
executables, symlinks, deleted code and unknown paths require full Android CI.
`docs/composer-dictation-device-matrix.md` remains a full-preflight input.
The invariant registry and manual surface JSON inventories are test-affecting
metadata: they never qualify as docs-only, but may use the activated PR precheck
when the complete diff is otherwise ordinary. Their validators remain required,
and full integration validates their Kotlin consumers. Invalid metadata fails
validation; executable/symlink modes and unknown paths select full preflight.
Document any future build/test input in the classifier.
An unavailable/empty diff, missing refs or any non-PR event also requires full CI.

The aggregate accepts skipped Android jobs only when classification succeeded
with `docs_only=true` on a PR and the separate tooling validators passed. It
rejects missing or unexpected outcomes, code-path skips, failures and cancellations. A docs fixup
on a code PR does not turn that PR into a docs-only candidate.

With queue prechecks disabled, ready PRs into `master` run every core check for the Zapstore distribution,
including coverage, screenshots, baseline packaging and the loopback ZSP v2 publisher
contract. Zapstore is the PR primary because its own source set carries the
self-updater, downloader and installer; Play's adds only a store-listing redirect.
Play is checked on PRs by compiling its main, unit-test and androidTest sources
and running the unit tests that read `BuildConfig.SELF_UPDATE_ENABLED`. Play's
complete unit suite and lint run in the full core matrix. Every complete unit suite
also verifies every committed
screenshot golden in the same execution; there are no separate screenshot test
runners. Each suite runs as six parallel shards packed by measured class duration
(`config/unit-test-shard-weights.tsv`; unlisted classes fall back to a name hash),
and the `coverage` job merges the Zapstore shards' Kover reports and checks that the shards together
compared every golden. PR, merge-group and branch-push lint checks main sources;
nightly and manual dispatch also lint unit and Android-test sources.

Release runtime verification and reproduction (with release lint) run on
`master` pushes, nightly, tags, manual dispatch and the merge queue. PRs run them
only when their path filters match release, signing, build or dependency inputs.
CodeQL runs on `develop` and `master` pushes, weekly and on dispatch, and
dependency submission runs on `develop` and `master` pushes; only `develop`'s
snapshot updates the repository dependency graph. None of these is a
required check. A failure in any of them is fixed through an owned PR.
The release-runtime DEX method budgets are also enforced by the required core
check in every merge group (see above), so they block merges even though
release runtime does not.

## Supplemental campaigns and draft PRs

With queue prechecks disabled, draft PRs into `master` run the fast lane: classification, tooling contracts, the ZSP v2
publishing contract, Zapstore lint and unit/screenshot tests, compilation, ktlint and
detekt. They defer coverage, baseline packaging, Compose reports, the Play check,
emulator workflows and release verification. `ready_for_review` starts a new run
with every applicable lane, so the required aggregate is recomputed for the ready
head. Draft and ready prechecks run the same jobs. In activated queue mode, a
ready run into `master` can reuse a matching draft result (see
[Same-content reuse](#same-content-reuse)). The aggregate accepts the draft skips only when the event is a draft PR,
and on drafts it reports as `Compile, test, ktlint, detekt, Android lint (draft
fast lane)`. The required context therefore comes only from a ready run, so a
green draft result cannot satisfy it after the PR is marked ready.
Do not rely on a green draft run for readiness; wait for the ready run.
The visual-description updater follows opening, reopening and pushes and displays at most
four inline comparisons, retaining links and the bounded list of all changes.

Compose compiler reports run on eligible `develop` and `master` pushes, nightly
runs, and manual dispatch and are skipped on PRs and merge groups. Independent unsigned
APK reproduction remains a supplemental campaign. A complete raw diff permits
its deferral for
known ordinary Kotlin/Java source, main resources, committed goldens, the detekt
baseline (`config/detekt/detekt-baseline.xml`, which every lane already enforces
through `:app:detekt`) and prose.
Validated invariant/manual-surface metadata also permits deferral while remaining
non-docs-only. Build, packaging, native pins, manifests, CI/tooling, executable/symlink changes,
unknown inputs or unavailable evidence run reproduction. In full mode, all other compilation,
full-unit/golden/coverage, style and lint gates stay required for ready PRs.
A mixed PR uses the most demanding classification of its entire diff.

Core CI runs daily at 02:43 UTC and reproduction at 03:17 UTC on default-branch
HEAD, including both campaigns. Manual dispatches run them too; tag reproduction
continues to require two independent builds and byte-for-byte comparison.
Check the scheduled run summary each day, investigate a failure using its logs
and artifacts, and fix the default branch through an owned PR. Do not publish a
release using yesterday's nightly result: require successful reproduction for
the exact release candidate via the tag/manual workflow, in addition to the
release runbook's signing and distribution gates. A nightly failure is not
permission to bypass those gates.

The existing aggregate check names remain required. A successful explicit
classification permits only the named supplemental skips; absent evidence,
failures, cancellations and unrelated skips remain red. Reproduction's aggregate
also requires both release-lint variants even when its two builds are deferred.
The nightly/manual/tag/master-push events cannot accept deferred reproduction
builds. Release workflows accept skipped lanes only for draft PRs.

Measure job requests, summed runner minutes, queue wait and time to final green
checks together. Adding fewer jobs does not guarantee a particular speedup.
This policy adds no paid runners or subscriptions. Further candidate-only release
or security deferral requires exact-head/current-base evidence that the readiness
and merge consumers enforce.

## Selective host tooling regressions

Every run retains actual metadata, guide, dependency, security, authorization,
fuzz-trigger and screenshot-owner validation. Maestro tests that inspect current
production UI source and screen coverage also remain unconditional.

Only the isolated attachment-fixture suite and Maestro artifact, offline-suite,
environment, host-pressure and SDK-image regression suites can be deferred.
The complete PR diff must contain only known ordinary source/resources/goldens,
prose or validated test metadata, with regular file modes. Any instrumented (`androidTest`)
input change, tooling/scripts/workflows, `.maestro` input, build/dependency
change, unknown/malformed diff, unavailable labels or `ci:full` runs all suites.
Missing classifier output also runs them. Merge-group, master, nightly and
manual events always run every host suite, independently of PR precheck mode.
This selection does not activate merge-queue mode or change its admission gates.
