# FuzzTriageCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/FuzzTriageCoverageTest.kt)

## Invariant

Every scheduled campaign target maps to a triage subtarget and fuzz test, and an unmappable finding still leaves a digest-only metadata receipt.

## Owning primitive or boundary

`scripts/fuzz-triage.sh` and `scripts/fuzz-run-campaign.sh`
