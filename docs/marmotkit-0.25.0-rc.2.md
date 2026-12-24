# MarmotKit 0.25.0-rc.2 Android feature provenance

Android pins the immutable `marmotkit-v0.25.0-rc.2` bundle built from MDK
`ee399ff72e3ca9bd56a06cac1515eab2fd69df6b`. The release tag resolves to that
commit. The downloaded Android archive's SHA-256 is
`1dce89c5138b558d7b5a8ab34ba962f413fa99278485981d121ddb28ff5cb8a5`, which
matches the lock, the sibling `.sha256` asset and the release asset digest.
[Published bundle](https://github.com/marmot-protocol/mdk/releases/tag/marmotkit-v0.25.0-rc.2)

The manifest omits its feature list, so the lock's
`app-performance-telemetry,otlp-export,product-analytics-export` selection is
verified from the builder rather than the manifest. The successful
[publishing run](https://github.com/marmot-protocol/mdk/actions/runs/51474358935)
ran `.github/workflows/rc-releases.yml` from `6a87f55dbf553d8f234082533afb5b6a5d4a694a`.
It resolved `SOURCE_SHA` to `ee399ff72e3ca9bd56a06cac1515eab2fd69df6b` and
`BUILDER_SHA` to `6a87f55dbf553d8f234082533afb5b6a5d4a694a`. The build logs for
[kotlin](https://github.com/marmot-protocol/mdk/actions/runs/51474358935/job/159116890547),
[arm64-v8a](https://github.com/marmot-protocol/mdk/actions/runs/51474358935/job/159116890567),
[armeabi-v7a](https://github.com/marmot-protocol/mdk/actions/runs/51474358935/job/159116890585),
[x86](https://github.com/marmot-protocol/mdk/actions/runs/51474358935/job/159116890530) and
[x86_64](https://github.com/marmot-protocol/mdk/actions/runs/51474358935/job/159116890608)
each show `OTLP_EXPORT=1`, `PRODUCT_ANALYTICS_EXPORT=1` and
`APP_PERFORMANCE_TELEMETRY=1` on the build step.

The [bindings workflow](https://github.com/marmot-protocol/mdk/blob/6a87f55dbf553d8f234082533afb5b6a5d4a694a/.github/workflows/bindings.yaml)
sets all three at workflow level. The Android build job takes
`APP_PERFORMANCE_TELEMETRY` from the identity step, which keeps it at `1`
because the source crate declares that feature. No build step overrides any of
the three. The
[feature mapping](https://github.com/marmot-protocol/mdk/blob/6a87f55dbf553d8f234082533afb5b6a5d4a694a/crates/marmot-uniffi/binding-features.sh)
turns them into `--features otlp-export`, `--features product-analytics-export`
and `--features app-performance-telemetry`. The
[build script](https://github.com/marmot-protocol/mdk/blob/6a87f55dbf553d8f234082533afb5b6a5d4a694a/crates/marmot-uniffi/kotlin-bindings.sh)
passes those flags to the host `cargo rustc` that the Kotlin generator reads and
to each ABI's `cargo rustc`. `marmot-uniffi` and `marmot-app` both declare
`default = []`, so no default feature adds to the selection. The
[Android assembly job](https://github.com/marmot-protocol/mdk/actions/runs/51474358935/job/159126107917)
passed `build-provenance.py verify android`. That check requires every input's
recorded feature set, source and builder commit to match.
