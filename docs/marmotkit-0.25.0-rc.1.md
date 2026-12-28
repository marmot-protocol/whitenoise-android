# MarmotKit 0.25.0-rc.1 Android feature provenance

Android pins the immutable `marmotkit-v0.25.0-rc.1` bundle built from MDK
`d56fdc9ae8eea76ea4926dce15a8bc7fd13858af`. The release tag resolves to that
commit. The downloaded Android archive's SHA-256 is
`b05bbc0f6bfa585cb70e56b5c294ecd434b1717453b0d4fbe3ebe46d239c4fb8`, which
matches the lock, the sibling `.sha256` asset and the release asset digest.
[Published bundle](https://github.com/marmot-protocol/mdk/releases/tag/marmotkit-v0.25.0-rc.1)

The manifest omits its feature list, so the lock's
`app-performance-telemetry,otlp-export,product-analytics-export` selection is
verified from the builder rather than the manifest. The successful
[publishing run](https://github.com/marmot-protocol/mdk/actions/runs/51186236155)
ran `.github/workflows/rc-releases.yml` from `d56fdc9a`. It resolved
`SOURCE_SHA` and `BUILDER_SHA` to the same commit. The build logs for
[kotlin](https://github.com/marmot-protocol/mdk/actions/runs/51186236155/job/158143591805),
[arm64-v8a](https://github.com/marmot-protocol/mdk/actions/runs/51186236155/job/158143591975),
[armeabi-v7a](https://github.com/marmot-protocol/mdk/actions/runs/51186236155/job/158143592066),
[x86](https://github.com/marmot-protocol/mdk/actions/runs/51186236155/job/158143591698) and
[x86_64](https://github.com/marmot-protocol/mdk/actions/runs/51186236155/job/158143591796)
each show `OTLP_EXPORT=1`, `PRODUCT_ANALYTICS_EXPORT=1` and
`APP_PERFORMANCE_TELEMETRY=1` on the build step.

The [bindings workflow](https://github.com/marmot-protocol/mdk/blob/d56fdc9ae8eea76ea4926dce15a8bc7fd13858af/.github/workflows/bindings.yaml)
sets all three at workflow level. The Android build job takes
`APP_PERFORMANCE_TELEMETRY` from the identity step, which keeps it at `1`
because the source crate declares that feature. No build step overrides any of
the three. The
[feature mapping](https://github.com/marmot-protocol/mdk/blob/d56fdc9ae8eea76ea4926dce15a8bc7fd13858af/crates/marmot-uniffi/binding-features.sh)
turns them into `--features otlp-export`, `--features product-analytics-export`
and `--features app-performance-telemetry`. The
[build script](https://github.com/marmot-protocol/mdk/blob/d56fdc9ae8eea76ea4926dce15a8bc7fd13858af/crates/marmot-uniffi/kotlin-bindings.sh)
passes those flags to the host `cargo rustc` that the Kotlin generator reads and
to each ABI's `cargo rustc`. `marmot-uniffi` and `marmot-app` both declare
`default = []`, so no default feature adds to the selection. The
[Android assembly job](https://github.com/marmot-protocol/mdk/actions/runs/51186236155/job/158153052741)
passed `build-provenance.py verify android`. That check requires every input's
recorded feature set, source and builder commit to match.
