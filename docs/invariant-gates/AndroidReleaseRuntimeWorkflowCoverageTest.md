# AndroidReleaseRuntimeWorkflowCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/AndroidReleaseRuntimeWorkflowCoverageTest.kt)

## Invariant

The release-runtime check, which no ruleset requires, aggregates production and Android 17 staging verification, and both lanes enforce post-R8 DEX method budgets on the APK they verify without skipping ART verification. The required Android CI check builds both shipping R8 variants in every merge group and fails on a budget violation, so an over-budget method cannot merge. A Firebase exemption cannot authorize Play publication.

## Owning primitive or boundary

`android-release-runtime.yml`, the `build-contracts` shipping phases in `android-ci.yml`, `scripts/verify-release-runtime.sh` and `scripts/dex_method_budget.py`
