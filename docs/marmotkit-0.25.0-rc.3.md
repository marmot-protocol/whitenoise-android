# MarmotKit 0.25.0-rc.3 Android feature provenance

Android pins the immutable `marmotkit-v0.25.0-rc.3` bundle built from MDK
`74de60948a5d955d8fde1374e993ad8c20ca5793`. The release tag resolves to that
commit. The downloaded Android archive's SHA-256 is
`f1b7f30d85dd50f36aee3da51be4f7cdbc3545e9f2650b7bf9160dc6446b9268`, which
matches the lock, the sibling `.sha256` asset and the release asset digest.
[Published bundle](https://github.com/marmot-protocol/mdk/releases/tag/marmotkit-v0.25.0-rc.3)

The manifest omits its feature list, so the lock's
`app-performance-telemetry,otlp-export,product-analytics-export` selection is
verified from the builder rather than the manifest. The successful
[publishing run](https://github.com/marmot-protocol/mdk/actions/runs/51695014055)
ran `.github/workflows/rc-releases.yml` from `10b10e39f6a742d55bdb2fc8867ad9f84e5b0e82`.
It resolved `SOURCE_SHA` to `74de60948a5d955d8fde1374e993ad8c20ca5793` and
`BUILDER_SHA` to `10b10e39f6a742d55bdb2fc8867ad9f84e5b0e82`. The build logs for
[kotlin](https://github.com/marmot-protocol/mdk/actions/runs/51695014055/job/159843091643),
[arm64-v8a](https://github.com/marmot-protocol/mdk/actions/runs/51695014055/job/159843091606),
[armeabi-v7a](https://github.com/marmot-protocol/mdk/actions/runs/51695014055/job/159843091571),
[x86](https://github.com/marmot-protocol/mdk/actions/runs/51695014055/job/159843091557) and
[x86_64](https://github.com/marmot-protocol/mdk/actions/runs/51695014055/job/159843091593)
each show `OTLP_EXPORT=1`, `PRODUCT_ANALYTICS_EXPORT=1` and
`APP_PERFORMANCE_TELEMETRY=1` on the build step.

The [bindings workflow](https://github.com/marmot-protocol/mdk/blob/10b10e39f6a742d55bdb2fc8867ad9f84e5b0e82/.github/workflows/bindings.yaml)
sets all three at workflow level. The Android build job takes
`APP_PERFORMANCE_TELEMETRY` from the identity step, which keeps it at `1`
because the source crate declares that feature. No build step overrides any of
the three. The
[feature mapping](https://github.com/marmot-protocol/mdk/blob/10b10e39f6a742d55bdb2fc8867ad9f84e5b0e82/crates/marmot-uniffi/binding-features.sh)
turns them into `--features otlp-export`, `--features product-analytics-export`
and `--features app-performance-telemetry`. The
[build script](https://github.com/marmot-protocol/mdk/blob/10b10e39f6a742d55bdb2fc8867ad9f84e5b0e82/crates/marmot-uniffi/kotlin-bindings.sh)
passes those flags to the host `cargo rustc` that the Kotlin generator reads and
to each ABI's `cargo rustc`. `marmot-uniffi` and `marmot-app` both declare
`default = []`, so no default feature adds to the selection. The
[Android assembly job](https://github.com/marmot-protocol/mdk/actions/runs/51695014055/job/159851719058)
passed `build-provenance.py verify android`. That check requires every input's
recorded feature set, source and builder commit to match.
