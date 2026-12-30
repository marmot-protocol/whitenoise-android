# MarmotKit 0.25.0-rc.4 Android feature provenance

Android pins the immutable `marmotkit-v0.25.0-rc.4` bundle built from MDK
`4523478ce966a84ee85cd45c3da2d3b56c093d1c`. The release tag resolves to that
commit. The downloaded Android archive's SHA-256 is
`36633953f975063011bd3e83faad103e64d52106414d3f13df81635f343dd7ca`, which
matches the lock, the sibling `.sha256` asset and the release asset digest.
[Published bundle](https://github.com/marmot-protocol/mdk/releases/tag/marmotkit-v0.25.0-rc.4)

The manifest omits its feature list, so the lock's
`app-performance-telemetry,otlp-export,product-analytics-export` selection is
verified from the builder rather than the manifest. The successful
[publishing run](https://github.com/marmot-protocol/mdk/actions/runs/51871677629)
ran `.github/workflows/rc-releases.yml` from `7dac9ffc7a9ff76367a794ad12cc0061f41fca59`.
It resolved `SOURCE_SHA` to `4523478ce966a84ee85cd45c3da2d3b56c093d1c` and
`BUILDER_SHA` to `7dac9ffc7a9ff76367a794ad12cc0061f41fca59`. The build logs for
[kotlin](https://github.com/marmot-protocol/mdk/actions/runs/51871677629/job/160404794807),
[arm64-v8a](https://github.com/marmot-protocol/mdk/actions/runs/51871677629/job/160404794805),
[armeabi-v7a](https://github.com/marmot-protocol/mdk/actions/runs/51871677629/job/160404794814),
[x86](https://github.com/marmot-protocol/mdk/actions/runs/51871677629/job/160404794830) and
[x86_64](https://github.com/marmot-protocol/mdk/actions/runs/51871677629/job/160404794798)
each show `OTLP_EXPORT=1`, `PRODUCT_ANALYTICS_EXPORT=1` and
`APP_PERFORMANCE_TELEMETRY=1` on the build step.

The [bindings workflow](https://github.com/marmot-protocol/mdk/blob/7dac9ffc7a9ff76367a794ad12cc0061f41fca59/.github/workflows/bindings.yaml)
sets all three at workflow level. The Android build job takes
`APP_PERFORMANCE_TELEMETRY` from the identity step, which keeps it at `1`
because the source crate declares that feature. No build step overrides any of
the three. The
[feature mapping](https://github.com/marmot-protocol/mdk/blob/7dac9ffc7a9ff76367a794ad12cc0061f41fca59/crates/marmot-uniffi/binding-features.sh)
turns them into `--features otlp-export`, `--features product-analytics-export`
and `--features app-performance-telemetry`. The
[build script](https://github.com/marmot-protocol/mdk/blob/7dac9ffc7a9ff76367a794ad12cc0061f41fca59/crates/marmot-uniffi/kotlin-bindings.sh)
passes those flags to the host `cargo rustc` that the Kotlin generator reads and
to each ABI's `cargo rustc`. `marmot-uniffi` and `marmot-app` both declare
`default = []`, so no default feature adds to the selection. The
[Android assembly job](https://github.com/marmot-protocol/mdk/actions/runs/51871677629/job/160411743462)
passed `build-provenance.py verify android`. That check requires every input's
recorded feature set, source and builder commit to match.
