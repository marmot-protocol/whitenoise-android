# White Noise Android — build recipes
# Run `just` with no args to list recipes.

set shell := ["bash", "-uc"]

# Load .env so local White Noise secrets reach recipes.

set dotenv-load := true

# Use Android Studio's bundled JBR so plain `java` works.

export JAVA_HOME := env("JAVA_HOME", "/Applications/Android Studio.app/Contents/jbr/Contents/Home")

# Feed the dev build's Goggles audit-log token. The dev flavor reads this
# WHITENOISE_* var directly (app/build.gradle.kts; documented in README).
# Leave it empty when unset so uploads skip rather than fail the build.

export WHITENOISE_DEV_AUDIT_LOG_AUTH_TOKEN := env("WHITENOISE_DEV_AUDIT_LOG_AUTH_TOKEN", "")

# Variant packages. Dev, production, and staging are separate application IDs so
# all three installs can coexist on one device. Activity stays in the Kotlin
# namespace, so launch commands need the full activity FQN, not the leading-dot
# shorthand.

DEV_PKG := "dev.ipf.whitenoise.android.dev"
PRODUCTION_PKG := "dev.ipf.whitenoise.android"
STAGING_PKG := "dev.ipf.whitenoise.android.staging"
MAIN_ACTIVITY := "dev.ipf.whitenoise.android.MainActivity"
PRODUCTION_APK_DIR := "app/build/outputs/apk/productionZapstore/release"
STAGING_APK_DIR := "app/build/outputs/apk/stagingZapstore/release"

_default:
    @just --list

# Build dev Zapstore debug APK (per-ABI splits + universal). Zapstore is the
# default local dev flavor — the direct-distribution channel with verified
# self-updates enabled.
debug:
    ./gradlew :app:assembleDevZapstoreDebug
    @ls -lh app/build/outputs/apk/devZapstore/debug/*.apk

# Install the dev Zapstore debug APK on the connected device.
install-debug:
    ./gradlew :app:installDevZapstoreDebug

# Launch the installed dev variant. Uses the activity FQN because
# Dev/staging application IDs include flavor suffixes, so `pkg/.MainActivity`

# shorthand doesn't resolve consistently.
launch-debug:
    adb shell am start -n {{ DEV_PKG }}/{{ MAIN_ACTIVITY }}

# Build, install, and launch the dev debug variant. One-shot dev workflow.
run-debug: install-debug launch-debug

# Uninstall the dev package.
uninstall-debug:
    adb uninstall {{ DEV_PKG }}

# Run unit tests for both distribution flavors.
test:
    ./gradlew :app:testDevZapstoreDebugUnitTest :app:testDevPlayDebugUnitTest

# Check the develop candidate and run any named unit tests in the selected distribution.
[positional-arguments]
precommit *tests:
    #!/usr/bin/env bash
    set -euo pipefail

    distribution="${WHITENOISE_PRECOMMIT_DISTRIBUTION:-Zapstore}"
    case "$distribution" in
        Zapstore|Play) ;;
        *)
            printf 'Expected Zapstore or Play, got %s\n' "$distribution" >&2
            exit 2
            ;;
    esac
    test_args=()
    for selector in "$@"; do
        if [[ "$selector" == -* || "$selector" != *[[:alnum:]_]* ]]; then
            printf 'Pass a scoped test class or method filter.\n' >&2
            exit 2
        fi
        test_args+=(--tests "$selector")
    done

    base="$(git merge-base HEAD origin/develop)"
    git diff --check "$base"
    python3 scripts/check_source_size_baseline.py --base "$base"
    python3 scripts/check_oversized_growth.py --base "$base"
    python3 scripts/check_manual_test_guide.py --base "$base"
    destinations=app/src/main/java/dev/ipf/whitenoise/android/ui/navigation/AppDestinations.kt
    if ! git diff --quiet "$base" -- "$destinations" config/maestro-screen-coverage.json; then
        python3 -m unittest scripts.test_maestro_runtime.RuntimeEvidenceTest.test_every_main_and_settings_route_has_named_cases
    fi

    if (( $# > 0 )); then
        ./gradlew ":app:testDev${distribution}DebugUnitTest" -Proborazzi.test.verify=true --max-workers=1 --no-daemon "${test_args[@]}"
    fi

# Lint Kotlin sources with ktlint (read-only; fails on violations). Also runs

# as part of `./gradlew check`.
lint:
    ./gradlew ktlintCheck

# Auto-format Kotlin sources with ktlint (rewrites files in place).
format:
    ./gradlew ktlintFormat

# Build signed production and staging release APKs (per-ABI splits + universal).
# Requires signing creds in local.properties. Gradle prepares the pinned,
# checksum-verified MarmotKit artifact automatically.
release:
    ./scripts/release.sh --flavor all

# Build the production arm64-v8a APK with pinned MarmotKit and print its folder.
apk: apk-production

# Build the production arm64-v8a APK.
apk-production:
    ./scripts/release.sh --flavor production --abi arm64-v8a
    @printf '%s\n' "$PWD/{{ PRODUCTION_APK_DIR }}"

# Build and independently verify the direct APK, Play AAB, release manifest,
# checksums, release notes, and store-asset archive as one production bundle.
production-release version="":
    ./scripts/prepare-production-release.sh {{ if version == "" { "" } else { "--expected-version " + version } }}

# Verify release metadata and checked-in Play/Zapstore listing assets.
verify-release-metadata:
    ./scripts/check-release-metadata.py

# Regenerate the icon and feature graphic; preserve curated phone screenshots.
store-assets:
    ./scripts/generate-store-assets.sh

# Install the checksum-pinned ZSP CLI version used by CI.
install-zsp:
    ./scripts/install-zsp.sh

# Verify the latest MarmotKit RC and preview the develop pin diff.
sync-rc:
    python3 scripts/sync_marmotkit_rc.py

# Promote the pinned MarmotKit RC to MDK's verified Stable release on a release branch.
promote-stable *args:
    python3 scripts/promote_marmotkit_stable.py {{ args }}

# Create an immutable annotated vYYYY.MM.DD release tag on a qualified master commit.
tag-release *args:
    python3 scripts/tag_release.py {{ args }}

# Build the staging arm64-v8a APK.
apk-staging:
    ./scripts/release.sh --flavor staging --abi arm64-v8a
    @printf '%s\n' "$PWD/{{ STAGING_APK_DIR }}"

# Backward-compatible alias: remote MarmotKit preparation makes every release
# use the same fast, verified dependency path.
release-fast:
    ./scripts/release.sh --flavor all

# Install the production arm64-v8a APK on a device for a release sanity check.
install-production:
    ./scripts/release.sh --flavor production --abi arm64-v8a
    adb install -r "$(ls -t {{ PRODUCTION_APK_DIR }}/whitenoise-production-v8a-release-*.apk | head -1)"

# Launch the installed production variant.
launch-production:
    adb shell am start -n {{ PRODUCTION_PKG }}/{{ MAIN_ACTIVITY }}

# Build, install, and launch the production variant.
run-production: install-production launch-production

# Uninstall the production variant.
uninstall-production:
    adb uninstall {{ PRODUCTION_PKG }}

# Install the arm64-v8a staging APK on the connected device.
install-staging:
    ./scripts/release.sh --flavor staging --abi arm64-v8a
    adb install -r "$(ls -t {{ STAGING_APK_DIR }}/whitenoise-staging-v8a-release-*.apk | head -1)"

# Launch the installed staging variant.
launch-staging:
    adb shell am start -n {{ STAGING_PKG }}/{{ MAIN_ACTIVITY }}

# Build, install, and launch the staging variant.
run-staging: install-staging launch-staging

# Uninstall the staging variant.
uninstall-staging:
    adb uninstall {{ STAGING_PKG }}

# Back-compat aliases for the default production release.
install-release: install-production

launch-release: launch-production

run-release: run-production

uninstall-release: uninstall-production

# Generate a new release keystore. ONE-TIME: refuses to overwrite an

# existing keystore. Writes credentials to local.properties.
keystore-gen:
    ./scripts/keystore-gen.sh

# Print SHA-256 fingerprint of the release keystore (useful for Play App

# Signing, FCM, etc.). Use `just keystore-fingerprint staging` for staging.
keystore-fingerprint flavor="production":
    @bash -c ' \
        set -euo pipefail; \
        flavor="$1"; \
        local_props="local.properties"; \
        prop_value() { \
            local key value; \
            for key in "$@"; do \
                if [[ -n "${!key:-}" ]]; then \
                    printf "%s\n" "${!key}"; \
                    return 0; \
                fi; \
                value=$(grep "^${key}=" "$local_props" 2>/dev/null | head -1 | cut -d= -f2- || true); \
                if [[ -n "$value" ]]; then \
                    printf "%s\n" "$value"; \
                    return 0; \
                fi; \
            done; \
            return 1; \
        }; \
        require_prop() { \
            local label="$1"; \
            shift; \
            prop_value "$@" || { \
                echo "error: missing $label signing value for $flavor" >&2; \
                exit 1; \
            }; \
        }; \
        case "$flavor" in \
            production) \
                path=$(require_prop KEYSTORE_PATH WHITENOISE_PRODUCTION_KEYSTORE_PATH WHITENOISE_KEYSTORE_PATH); \
                pw=$(require_prop KEYSTORE_PASSWORD WHITENOISE_PRODUCTION_KEYSTORE_PASSWORD WHITENOISE_KEYSTORE_PASSWORD); \
                key_alias=$(require_prop KEY_ALIAS WHITENOISE_PRODUCTION_KEY_ALIAS WHITENOISE_KEY_ALIAS); \
                ;; \
            staging) \
                path=$(require_prop KEYSTORE_PATH WHITENOISE_STAGING_KEYSTORE_PATH); \
                pw=$(require_prop KEYSTORE_PASSWORD WHITENOISE_STAGING_KEYSTORE_PASSWORD); \
                key_alias=$(require_prop KEY_ALIAS WHITENOISE_STAGING_KEY_ALIAS); \
                ;; \
            *) \
                echo "error: unsupported flavor: $flavor (expected production or staging)" >&2; \
                exit 1; \
                ;; \
        esac; \
        keytool -list -v -keystore "$path" -alias "$key_alias" -storepass "$pw" | grep -E "SHA(1|256):" \
    ' bash "{{ flavor }}"

# Clean all build outputs.
clean:
    ./gradlew clean
