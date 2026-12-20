# Reproducible APK builds (#1261)

This document describes what the repository verifies today for release APK
reproducibility and what remains out of scope.

## What is verified

`scripts/repro-verify.sh` checks **packaging determinism** for the **unsigned**
**production** + **Zapstore** + **arm64-v8a** + **release** variant:

- Two isolated git checkouts of the **same commit** (different paths on disk).
- A minimal build environment with fixed locale/time zone plus isolated `HOME`
  and Gradle state; local Gradle settings and app runtime variables are not
  inherited.
- A separate `GRADLE_USER_HOME` for each build. CI restores only downloaded
  Maven dependencies, the Gradle wrapper distribution, and pinned MarmotKit inputs
  from earlier runs. Task outputs, transforms, and configuration caches are never
  restored; both builds explicitly disable Gradle build/configuration caching.
  Both runners restore the same input cache; only the first runner saves it.
- No `local.properties`, no `app/google-services.json`, and no release signing
  environment variables (defaults / empty runtime config only).
- The exact MarmotKit Android archive is pinned by immutable URL, source SHA,
  and SHA-256. Each isolated build verifies and extracts that same archive
  through Gradle before compiling its Kotlin and JNI payload.
- Compose UI uses the official `ui-android:1.13.0-beta01` artifact selected by
  `compose-bom-beta:2026.10.00`. No local Compose sources, replacement classes or
  AAR transforms are applied. See [the RectList fix provenance](compose-rectlist-fix.md).
  Retrace candidate crashes with that APK's own mapping and its resolved sources.
- The prebuilt `libjnidispatch.so` (JNA) and `libmarmot_uniffi.so` (MarmotKit)
  are packaged without stripping, preserving their dependency bytes.
  Independent runners previously produced stripped and unstripped copies with
  identical loadable code but different ELF
  metadata. Other native libraries retain their existing packaging settings.
- The two resulting APK files must be **byte-identical**.
- Each APK must be **unsigned** (`apksigner verify` must exit 1 with output
  beginning `DOES NOT VERIFY`).

CI workflow [`.github/workflows/android-repro-verify.yml`](../.github/workflows/android-repro-verify.yml)
runs two independent builds on separate runners through `scripts/repro-ci.sh`,
using the same build helpers as the local script, on `master` and tag pushes,
nightly, manual dispatch and in the merge queue. Pull requests run it only when
its path filter matches release, signing, build or dependency inputs, and not
while draft. Within a PR run, known ordinary source/prose diffs still defer the
two builds. When they run,
the required comparison job checks source identity, matching recorded toolchain
inputs, unsignedness, and APK bytes. See [CI request policy](ci-request-policy.md)
for conservative whole-diff classification and nightly failure handling.
Production and staging release lint run once each in separate required jobs.
APK assembly in this verifier and PR runtime builds excludes those duplicate
lint tasks; the reproducibility gate also requires both lint jobs to succeed.
The local script verifies packaging determinism without running release lint.
Scheduled, tag, and manual runs publish the verified unsigned APK, `SHA256SUMS`, and a toolchain
report as workflow artifacts. Both build jobs transfer unverified APKs through
one-day workflow artifacts, including on pull requests; these are comparison
inputs, not release candidates. Pull requests do not publish the verified artifact.
The unsigned artifact is same-run comparison evidence for the workflow run (90-day
artifact retention); it is not a durable release distribution asset.

## Inputs for the distributed APK

A passing two-build check establishes that the sanitized APK can be built
twice. It does not establish that a user downloaded those bytes. Before
comparing a rebuild with the direct APK, account for the following inputs
([#2915](https://github.com/marmot-protocol/whitenoise-android/issues/2915)).

Compare the [production workflow](../.github/workflows/android-production-release.yml)
and [release preparation](../scripts/prepare-production-release.sh) with the
[isolated build](../scripts/repro-verify.sh) at the **same commit**. The
[app build](../app/build.gradle.kts) checks `local.properties` before the
environment for each runtime property. Start with a clean checkout and no
local overrides. Record effective inputs by name, including empty values and
defaults, without dumping the runner environment.

| Input | Production arm64 direct APK | Isolated build |
| --- | --- | --- |
| Source and identity | Record the release tag, full commit, application ID, version name and code. The generated app revision embeds the short and full SHA. | Sets `GITHUB_SHA` to the verified commit. Match `productionZapstoreRelease`, `arm64-v8a` and `testOnly=false`. The date in the output filename is not a version. |
| Firebase | The Google Services plugin generates resources from the matching Android client in `app/google-services.json`. The release checks require `google_app_id` and `gcm_defaultSenderId`. | Removes the file, so the plugin and its generated resources are absent. Those two required IDs alone do not describe every generated resource. |
| Push | `WHITENOISE_PRODUCTION_PUSH_SERVER_PUBKEY_HEX` (fallback `WHITENOISE_PUSH_SERVER_PUBKEY_HEX`) and `WHITENOISE_PUSH_RELAY_HINT` identify the public server and relay. | Empty server key and the relay default from Gradle. |
| Metrics and audit | `WHITENOISE_OTLP_ENDPOINT`, `WHITENOISE_AUDIT_OTLP_ENDPOINT` and the corresponding `WHITENOISE_OTLP_AUTH_TOKEN` and `WHITENOISE_AUDIT_OTLP_AUTH_TOKEN`. | Default endpoints and empty tokens. Changing runtime consent does not change compiled values. |
| Product analytics | `WHITENOISE_PRODUCTION_PRODUCT_EVENTS_ENDPOINT`, `WHITENOISE_PRODUCTION_PRODUCT_APP_KEY` and `WHITENOISE_PRODUCTION_PRODUCT_OPERATOR`. | Empty build fields. |
| GIF search | `GIPHY_API_KEY_WN_ANDROID` supplies a client API key. | Empty build field. |
| Build inputs | Match the Gradle wrapper, resolved dependencies, JDK, SDK, build tools, NDK, baseline profiles, ABI-specific [media decoder](../scripts/prepare_media_decoder.py) and [MarmotKit archive](../app/src/main/marmotkit/MARMOT_VERSION). | Compare recorded toolchain inputs and archive hashes. The limits on those records are listed below. |
| Signing | The direct APK uses the app signing certificate. The Play upload certificate belongs to a different artifact. | `WHITENOISE_ALLOW_UNSIGNED_RELEASE=true` permits an unsigned verification build. |

This inventory grants no permission to publish credentials. A public input
manifest needs an explicit list of client resources and settings. Review
client keys and ingestion tokens for scope and server-side abuse controls
before including any values. Keep private credentials out of the app and
manifest. Never export the whole Firebase file, signing material, service
account JSON or CI credentials.

## Compare a direct signed APK with an unsigned rebuild

Use a trusted checkout of the verifier and a reviewed, locally fetched release
tag. Put the public `release-manifest.json` and the original
`whitenoise-android-<version>-arm64-v8a.apk` together in `$RELEASE_DIR`.
Use the unsigned output of the two isolated builds for `$UNSIGNED`.
For the 2026.11.17 release the sanitized builds are expected to **fail**
this comparison because the production client inputs are unavailable.

```sh
venv="$(mktemp -d)"
python3 -m venv "$venv"
. "$venv/bin/activate"
python3 -m pip install --only-binary=:all: --require-hashes -r scripts/repro-apk-requirements.txt
python3 scripts/compare_signed_apk.py android-v2026.11.17 "$RELEASE_DIR" "$UNSIGNED" \
  --build-tools "$ANDROID_HOME/build-tools/36.0.0"
```

The verifier accepts annotated `vYYYY.M.D` and legacy `android-vYYYY.M.D`
tags with a manifest digest. Establish trust in that tag separately. It
checks the commit, version, package, ABI, artifact digest and signing
certificate using the direct APK pin in
[release policy](../config/android-release.properties). It copies the
verified v2/v3 signing block onto a temporary copy of the rebuild with
hash-pinned `apksigcopier`, allowing only the signer's zero padding to a
4 KiB boundary and corresponding central directory offset update. It compares
every byte with the distribution APK and verifies the resulting signature
again. It never recompresses entries or removes resources. A match establishes
file equality after signing. Build provenance still requires the independent
source and toolchain records above.

The reproduction workflow exercises this path with a disposable test key
after comparing both unsigned outputs. To repeat locally on Linux, activate
the environment above and run
`scripts/test-repro-verify.sh --signed "$FIRST_UNSIGNED" "$SECOND_UNSIGNED"`.
The test signs the first APK, compares the second, and rejects an incorrect
certificate, signed input, ZIP comment and changes to the binary manifest,
DEX, resources and native code. The test key and signed output stay in a
temporary directory.

## What is not verified

- **Public rebuild of the shipped APK** — the test key exercises the
  comparison. An approved, versioned public input manifest and a matching
  production rebuild remain open in [#2915](https://github.com/marmot-protocol/whitenoise-android/issues/2915).
- **Rebuilding MarmotKit from Rust source** — this verifier consumes the
  immutable release archive and verifies its MDK source identity and checksum;
  reproducing the archive from its Rust/NDK toolchain remains an upstream MDK
  concern ([MDK #814](https://github.com/marmot-protocol/mdk/issues/814)).
- **Staging / dev flavors**, other ABIs, Play distribution, or PR preview APKs.
- **Hermetic cross-toolchain reproducibility.** The workflow pins Ubuntu 24.04 and
  exact Temurin **21.0.7+6.0.LTS** as `JAVA_HOME`. The verifier runs Gradle with
  `--no-daemon`, restricts toolchain discovery in an isolated `GRADLE_USER_HOME`
  (`org.gradle.java.installations.paths` plus auto-detect/auto-download disabled),
  and records each Gradle build JVM’s actual home, vendor, version, and runtime
  version from a generated init script. Those properties must match the configured
  `JAVA_HOME` JVM and match between both builds (the
  `gradle/gradle-daemon-jvm.properties` criteria remain unchanged). This report
  covers the JVM executing Gradle, not separate compiler or worker processes.
  The Gradle wrapper checksum and repository dependency versions are pinned, and CI
  records the app's resolved Gradle SDK boot classpath and selected platform,
  build-tools, NDK and optional CMake package contents in `repro-build-environment.txt`.
  This includes the actual APK verifier's build-tools package if it differs from AGP's selection.
  These inputs must match across runners. The complete installed platform/build-tools
  inventory remains in `repro-installed-sdk-inventory.txt` as diagnostic evidence;
  unused hosted-image packages do not define the build's toolchain. Android SDK packages and
  Maven dependencies are not yet pinned by repository-owned content hashes.
  MarmotKit is pinned separately by the repository-owned lock and archive SHA-256.
  The local script checks path/build-order determinism on one host. CI additionally
  checks two independent runners with identical recorded toolchain inputs; it does
  not claim reproducibility across arbitrary toolchains or operating systems.
- **Gradle archive knobs** such as `preserveFileTimestamps` / `reproducibleFileOrder`
  on `AbstractArchiveTask` — Android APK packaging does not use that path; they
  would not change APK output here.
- **`SOURCE_DATE_EPOCH`** — AGP does not apply it automatically for APK
  packaging; setting it alone would not change outputs without additional wiring.

## Third-party verification from a tag

Check out the tag and reproduce the environment recorded in the workflow's
`repro-build-environment.txt` artifact. CI uses Ubuntu 24.04, exact Temurin
21.0.7+6.0.LTS as `JAVA_HOME`, records each build’s actual JVM properties in the
toolchain report, and lists the apksigner path used for unsigned checks; the report
also lists resolved Android SDK package contents and wrapper checksums. The script
currently requires Linux with Bash and GNU coreutils/findutils. Then run:

```bash
git checkout <tag>
export JAVA_HOME=/path/to/jdk-21
export ANDROID_HOME=/path/to/Android/Sdk
./scripts/repro-verify.sh --ref HEAD
```

On success the script prints `repro-verify: OK` and a `sha256=…` line. Compare
that digest to the `SHA256SUMS` file attached to the matching
**Android Reproducible Release Verify** workflow run for the tag. A mismatch on a
different host first means the toolchain inputs must be reconciled; it is not by
itself evidence of source tampering.

To compare against the artifact file directly:

```bash
sha256sum -c SHA256SUMS
```

## Local unsigned smoke build (single tree)

For a fast local compile smoke test only:

```bash
export WHITENOISE_ALLOW_UNSIGNED_RELEASE=true
export GITHUB_SHA="$(git rev-parse HEAD)"
./gradlew :app:assembleProductionZapstoreRelease \
  -Pandroid.injected.build.abi=arm64-v8a \
  -Pandroid.injected.testOnly=false
```

This is not equivalent to reproducibility verification. It omits the sanitized
environment, separate `GRADLE_USER_HOME` values, `--no-daemon`, the JVM-report
init script and property, removal of local signing inputs, the second build,
unsignedness checks, and byte comparison. Use `scripts/repro-verify.sh` for the
actual invariant.

Unsigned release APKs may land under
`app/build/intermediates/apk/productionZapstore/release/` rather than
`outputs/apk/` when signing is not configured.

## Release signing guard

Normal signed release workflows are unchanged. Release packaging still **fails**
without signing credentials unless `WHITENOISE_ALLOW_UNSIGNED_RELEASE=true` is set
explicitly (as the verifier does internally).
