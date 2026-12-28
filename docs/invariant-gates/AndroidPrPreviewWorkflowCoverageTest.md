# AndroidPrPreviewWorkflowCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/AndroidPrPreviewWorkflowCoverageTest.kt)

## Invariant

Optimizer diagnostics stay bound to the same unsigned preview APK and never enter the publisher's input. Preview requests run only from master. Preview signing runs inside the `android-preview-signing` environment and no other workflow references preview signing secrets. Repro verification caches only inputs verified on use (no Gradle wrapper, no broad restore key).

## Owning primitive or boundary

`android-pr-apk.yml`, `android-pr-preview-publish.yml` and `android-repro-verify.yml` workflows
