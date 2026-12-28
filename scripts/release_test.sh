#!/usr/bin/env bash

set -euo pipefail

REPO_DIR="$(cd "$(dirname "$0")/.." && pwd)"
RELEASE_SCRIPT_UNDER_TEST="${RELEASE_SCRIPT_UNDER_TEST:-$REPO_DIR/scripts/release.sh}"
FIXTURE_DIR="$(mktemp -d)"
trap 'rm -rf "$FIXTURE_DIR"' EXIT

mkdir -p "$FIXTURE_DIR/repo/app/src/main/marmotkit" "$FIXTURE_DIR/repo/scripts" "$FIXTURE_DIR/bin"
cp "$RELEASE_SCRIPT_UNDER_TEST" "$FIXTURE_DIR/repo/scripts/release.sh"
cp "$REPO_DIR/scripts/check_marmotkit_release_channel.py" \
  "$REPO_DIR/scripts/check_marmotkit_stable_promotion.py" \
  "$REPO_DIR/scripts/prepare_marmotkit_artifact.py" \
  "$REPO_DIR/scripts/require_green_android_ci.py" \
  "$REPO_DIR/scripts/sync_marmotkit_rc.py" "$FIXTURE_DIR/repo/scripts/"
chmod +x "$FIXTURE_DIR/repo/scripts/release.sh"

# Use the deployed pre-rollout source and digest for the legacy Stable fixture.
write_marmotkit_lock() {
  local version="$1"
  local tag="marmotkit-v$version"
  local archive="marmotkit-android-$version"
  sed -e "s|^artifact-id=.*|artifact-id=$version|" \
    -e "s|^artifact-tag=.*|artifact-tag=$tag|" \
    -e "s|^artifact-url=.*|artifact-url=https://github.com/marmot-protocol/mdk/releases/download/$tag/$archive.zip|" \
    -e "s|^archive-root=.*|archive-root=$archive|" \
    -e 's|^mdk-sha=.*|mdk-sha=3fce95465cdea1edc8456dbd1c6691d1c8dc1f2e|' \
    -e 's|^mdk-short-sha=.*|mdk-short-sha=3fce9546|' \
    -e 's|^artifact-sha256=.*|artifact-sha256=9f4dd11478265a24a98f1f0c40768b7e8eba8f1fbd4fe7b129b2f09198e3a8e4|' \
    "$REPO_DIR/app/src/main/marmotkit/MARMOT_VERSION" > "$FIXTURE_DIR/repo/app/src/main/marmotkit/MARMOT_VERSION"
}

touch "$FIXTURE_DIR/release.p12"
touch "$FIXTURE_DIR/compact.gradle"

cat > "$FIXTURE_DIR/bin/java" <<'EOF'
#!/usr/bin/env bash
exit 0
EOF

cat > "$FIXTURE_DIR/bin/aapt" <<'EOF'
#!/usr/bin/env bash
printf '%s\n' "$*" >> "$RELEASE_TEST_AAPT_LOG"
case "$*" in
  "dump xmltree "*)
    printf 'E: manifest (line=2)\n'
    ;;
  "dump resources "*)
    if [[ "${RELEASE_TEST_INCLUDE_FIREBASE_RESOURCES:-true}" == "true" ]]; then
      printf 'resource 0x7f120001 dev.ipf.whitenoise.android:string/google_app_id\n'
      printf 'resource 0x7f120002 dev.ipf.whitenoise.android:string/gcm_defaultSenderId\n'
    fi
    ;;
esac
EOF

cat > "$FIXTURE_DIR/bin/unzip" <<'EOF'
#!/usr/bin/env bash
if [[ "${RELEASE_TEST_INCLUDE_PUSH_CONFIG:-true}" == "true" ]]; then
  printf '%s\n' "$WHITENOISE_PRODUCTION_PUSH_SERVER_PUBKEY_HEX"
  printf '%s\n' "$WHITENOISE_PUSH_RELAY_HINT"
fi
EOF

cat > "$FIXTURE_DIR/bin/strings" <<'EOF'
#!/usr/bin/env bash
cat
EOF

# The verifier has its own tests; record which APKs it is asked to check.
cat > "$FIXTURE_DIR/repo/scripts/verify-baseline-profile.sh" <<'EOF'
#!/usr/bin/env bash
printf '%s\n' "$(basename "$1")" >> "$RELEASE_TEST_PROFILE_LOG"
if [[ "$1" == *"${RELEASE_TEST_BAD_PROFILE:-no such APK}"* ]]; then
  echo 'Bad install-time Baseline Profile' >&2
  exit 1
fi
EOF

cat > "$FIXTURE_DIR/repo/gradlew" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
printf '%s\n' "$*" >> "$RELEASE_TEST_GRADLE_LOG"
python3 -c 'import json, sys; print(json.dumps(sys.argv[1:]))' "$@" >> "$RELEASE_TEST_GRADLE_ARGV_LOG"
mkdir -p \
  app/build/outputs/apk/productionZapstore/release \
  app/build/outputs/apk/stagingZapstore/release
case "${1:-}" in
  :app:assembleStagingZapstoreRelease)
    touch \
      app/build/outputs/apk/stagingZapstore/release/app-staging-zapstore-universal-release.apk \
      app/build/outputs/apk/stagingZapstore/release/app-staging-zapstore-arm64-v8a-release.apk
    ;;
  *)
    touch \
      app/build/outputs/apk/productionZapstore/release/app-production-zapstore-universal-release.apk \
      app/build/outputs/apk/productionZapstore/release/app-production-zapstore-arm64-v8a-release.apk
    ;;
esac
EOF
chmod +x \
  "$FIXTURE_DIR/bin/java" \
  "$FIXTURE_DIR/bin/aapt" \
  "$FIXTURE_DIR/bin/unzip" \
  "$FIXTURE_DIR/bin/strings" \
  "$FIXTURE_DIR/repo/gradlew"

export RELEASE_TEST_AAPT_LOG="$FIXTURE_DIR/aapt.log"
export RELEASE_TEST_GRADLE_LOG="$FIXTURE_DIR/gradle.log"
export RELEASE_TEST_GRADLE_ARGV_LOG="$FIXTURE_DIR/gradle-argv.jsonl"
export RELEASE_TEST_PROFILE_LOG="$FIXTURE_DIR/profile.log"
export RELEASE_TEST_INCLUDE_FIREBASE_RESOURCES="true"
export RELEASE_TEST_INCLUDE_PUSH_CONFIG="true"
export WHITENOISE_PRODUCTION_KEYSTORE_PATH="$FIXTURE_DIR/release.p12"
export WHITENOISE_PRODUCTION_KEY_ALIAS="release"
export WHITENOISE_PRODUCTION_KEYSTORE_PASSWORD="password"
export WHITENOISE_PRODUCTION_KEY_PASSWORD="password"

assert_profile_checks() {
  local actual
  actual="$(LC_ALL=C sort "$RELEASE_TEST_PROFILE_LOG")"
  if [[ "$actual" != "$1" ]]; then
    printf 'error: wrong APKs checked for the install-time profile\n  expected: %s\n  actual:   %s\n' "$1" "$actual" >&2
    exit 1
  fi
}

assert_exact_gradle_invocations() {
  python3 - "$RELEASE_TEST_GRADLE_ARGV_LOG" "$@" <<'PY'
import json
import sys
from pathlib import Path

log_path = Path(sys.argv[1])
expected_invocations = [json.loads(spec) for spec in sys.argv[2:]]
lines = [line for line in log_path.read_text(encoding="utf-8").splitlines() if line.strip()]
actual_invocations = [json.loads(line) for line in lines]

if actual_invocations != expected_invocations:
    raise SystemExit(
        "error: Gradle invocations did not match exact expected argv\n"
        f"  expected: {expected_invocations}\n"
        f"  actual:   {actual_invocations}"
    )
PY
}

: > "$RELEASE_TEST_AAPT_LOG"
: > "$RELEASE_TEST_GRADLE_LOG"
: > "$RELEASE_TEST_GRADLE_ARGV_LOG"

write_marmotkit_lock 0.19.0-rc.1
if output="$({
  cd "$FIXTURE_DIR/repo"
  PATH="$FIXTURE_DIR/bin:$PATH" ./scripts/release.sh --abi universal
} 2>&1)" || [[ "$output" != *"artifact-id must be a final X.Y.Z version"* ]]; then
  printf 'error: production release did not reject the RC pin\n%s\n' "$output" >&2
  exit 1
fi
if [[ -s "$RELEASE_TEST_GRADLE_LOG" ]]; then
  echo 'error: Gradle ran before the RC pin was rejected' >&2
  exit 1
fi

write_marmotkit_lock 0.20.0
for flavor in production all; do
  if output="$({
    cd "$FIXTURE_DIR/repo"
    PATH="$FIXTURE_DIR/bin:$PATH" ./scripts/release.sh --flavor "$flavor" --abi universal
  } 2>&1)" || [[ "$output" != *"record the staging tag and MDK promotion"* ]]; then
    printf 'error: %s release did not reject a Stable pin without promotion evidence\n%s\n' "$flavor" "$output" >&2
    exit 1
  fi
done
if [[ -s "$RELEASE_TEST_GRADLE_LOG" ]]; then
  echo 'error: Gradle ran before the unverified Stable pin was rejected' >&2
  exit 1
fi

write_marmotkit_lock 0.19.0
set +e
output="$({
  cd "$FIXTURE_DIR/repo"
  PATH="$FIXTURE_DIR/bin:$PATH" ./scripts/release.sh --abi universal
} 2>&1)"
status=$?
set -e

if (( status == 0 )); then
  printf 'error: production release succeeded without google-services.json\n%s\n' "$output" >&2
  exit 1
fi
if [[ "$output" != *"google-services.json"* || "$output" != *"dev.ipf.whitenoise.android"* ]]; then
  printf 'error: missing Firebase config failure was not actionable\n%s\n' "$output" >&2
  exit 1
fi
if [[ -s "$RELEASE_TEST_GRADLE_LOG" ]]; then
  echo 'error: Gradle ran before the missing Firebase config was rejected' >&2
  exit 1
fi

cat > "$FIXTURE_DIR/repo/app/google-services.json" <<'EOF'
{
  "client": [
    {
      "client_info": {
        "android_client_info": {
          "package_name": "dev.ipf.whitenoise.android.dev"
        }
      }
    }
  ]
}
EOF

set +e
output="$({
  cd "$FIXTURE_DIR/repo"
  PATH="$FIXTURE_DIR/bin:$PATH" ./scripts/release.sh --abi universal
} 2>&1)"
status=$?
set -e

if (( status == 0 )); then
  printf 'error: production release accepted google-services.json without the production client\n%s\n' "$output" >&2
  exit 1
fi
if [[ "$output" != *"google-services.json"* || "$output" != *"dev.ipf.whitenoise.android"* ]]; then
  printf 'error: mismatched Firebase client failure was not actionable\n%s\n' "$output" >&2
  exit 1
fi
if [[ -s "$RELEASE_TEST_GRADLE_LOG" ]]; then
  echo 'error: Gradle ran before the mismatched Firebase config was rejected' >&2
  exit 1
fi

cat > "$FIXTURE_DIR/repo/app/google-services.json" <<'EOF'
{
  "client": [
    {
      "client_info": {
        "android_client_info": {
          "package_name": "dev.ipf.whitenoise.android"
        }
      }
    }
  ]
}
EOF

set +e
output="$({
  cd "$FIXTURE_DIR/repo"
  PATH="$FIXTURE_DIR/bin:$PATH" ./scripts/release.sh --abi universal
} 2>&1)"
status=$?
set -e

if (( status == 0 )); then
  printf 'error: production release succeeded without a MIP-05 push server public key\n%s\n' "$output" >&2
  exit 1
fi
if [[ "$output" != *"WHITENOISE_PRODUCTION_PUSH_SERVER_PUBKEY_HEX"* ]]; then
  printf 'error: missing production push-key failure was not actionable\n%s\n' "$output" >&2
  exit 1
fi
if [[ -s "$RELEASE_TEST_GRADLE_LOG" ]]; then
  echo 'error: Gradle ran before the missing production push key was rejected' >&2
  exit 1
fi

export WHITENOISE_PRODUCTION_PUSH_SERVER_PUBKEY_HEX="deadbeef"
set +e
output="$({
  cd "$FIXTURE_DIR/repo"
  PATH="$FIXTURE_DIR/bin:$PATH" ./scripts/release.sh --abi universal
} 2>&1)"
status=$?
set -e
if (( status == 0 )) || [[ "$output" != *"64 hexadecimal characters"* ]]; then
  printf 'error: malformed production push key was not rejected clearly\n%s\n' "$output" >&2
  exit 1
fi

export WHITENOISE_PRODUCTION_PUSH_SERVER_PUBKEY_HEX="aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
export WHITENOISE_PUSH_RELAY_HINT="https://relay.example"
set +e
output="$({
  cd "$FIXTURE_DIR/repo"
  PATH="$FIXTURE_DIR/bin:$PATH" ./scripts/release.sh --abi universal
} 2>&1)"
status=$?
set -e
if (( status == 0 )) || [[ "$output" != *"valid wss:// URI"* ]]; then
  printf 'error: malformed production push relay hint was not rejected clearly\n%s\n' "$output" >&2
  exit 1
fi

export WHITENOISE_PUSH_RELAY_HINT="wss://relay.example:not-a-port"
set +e
output="$({
  cd "$FIXTURE_DIR/repo"
  PATH="$FIXTURE_DIR/bin:$PATH" ./scripts/release.sh --abi universal
} 2>&1)"
status=$?
set -e
if (( status == 0 )) || [[ "$output" != *"valid wss:// URI"* ]]; then
  printf 'error: non-numeric production push relay port was not rejected clearly\n%s\n' "$output" >&2
  exit 1
fi

export WHITENOISE_PUSH_RELAY_HINT="wss://relay.example"

set +e
output="$({
  cd "$FIXTURE_DIR/repo"
  PATH="$FIXTURE_DIR/bin:$PATH" ./scripts/release.sh --abi universal \
    --gradle-init-script "$FIXTURE_DIR/compact.gradle"
} 2>&1)"
status=$?
set -e

if (( status != 0 )); then
  printf 'error: universal release invocation failed with status %d\n%s\n' "$status" "$output" >&2
  exit "$status"
fi

selected_apk="$FIXTURE_DIR/repo/app/build/outputs/apk/productionZapstore/release/app-production-zapstore-universal-release.apk"

if [[ "$output" != *"==> Selected: $selected_apk"* ]]; then
  printf 'error: universal APK was not selected\n%s\n' "$output" >&2
  exit 1
fi

if ! grep -Fq -- ':app:assembleProductionZapstoreRelease' "$RELEASE_TEST_GRADLE_LOG"; then
  echo 'error: Zapstore release task was not invoked' >&2
  exit 1
fi
if ! grep -Fq -- '-Pandroid.injected.testOnly=false' "$RELEASE_TEST_GRADLE_LOG"; then
  echo 'error: release build did not disable testOnly' >&2
  exit 1
fi
assert_exact_gradle_invocations \
  "[\":app:assembleProductionZapstoreRelease\", \"-Pandroid.injected.testOnly=false\", \"-Pkotlin.compiler.execution.strategy=in-process\", \"--no-daemon\", \"-I\", \"$FIXTURE_DIR/compact.gradle\"]"
if ! grep -Fq -- "-I $FIXTURE_DIR/compact.gradle" "$RELEASE_TEST_GRADLE_LOG"; then
  echo 'error: trusted Gradle init script was not applied' >&2
  exit 1
fi
if grep -Fq -- '-Pandroid.injected.build.abi=' "$RELEASE_TEST_GRADLE_LOG"; then
  echo 'error: universal build unexpectedly received a per-ABI Gradle property' >&2
  exit 1
fi
if ! grep -Fq -- "dump xmltree $selected_apk AndroidManifest.xml" "$RELEASE_TEST_AAPT_LOG"; then
  echo 'error: selected universal APK was not checked with aapt' >&2
  exit 1
fi
if ! grep -Fq -- "dump resources $selected_apk" "$RELEASE_TEST_AAPT_LOG"; then
  echo 'error: selected universal APK resources were not checked with aapt' >&2
  exit 1
fi

: > "$RELEASE_TEST_AAPT_LOG"
: > "$RELEASE_TEST_GRADLE_LOG"
rm -f "$selected_apk"
export RELEASE_TEST_INCLUDE_FIREBASE_RESOURCES="false"
set +e
output="$({
  cd "$FIXTURE_DIR/repo"
  PATH="$FIXTURE_DIR/bin:$PATH" ./scripts/release.sh --abi universal
} 2>&1)"
status=$?
set -e
export RELEASE_TEST_INCLUDE_FIREBASE_RESOURCES="true"

if (( status == 0 )); then
  printf 'error: production release accepted an APK without Firebase resources\n%s\n' "$output" >&2
  exit 1
fi
if [[ "$output" != *"google_app_id"* || "$output" != *"gcm_defaultSenderId"* ]]; then
  printf 'error: missing packaged Firebase resource failure was not actionable\n%s\n' "$output" >&2
  exit 1
fi
if ! grep -Fq -- "dump resources $selected_apk" "$RELEASE_TEST_AAPT_LOG"; then
  echo 'error: APK resources were not inspected before rejection' >&2
  exit 1
fi

: > "$RELEASE_TEST_AAPT_LOG"
: > "$RELEASE_TEST_GRADLE_LOG"
rm -f "$selected_apk"
export RELEASE_TEST_INCLUDE_PUSH_CONFIG="false"
set +e
output="$({
  cd "$FIXTURE_DIR/repo"
  PATH="$FIXTURE_DIR/bin:$PATH" ./scripts/release.sh --abi universal
} 2>&1)"
status=$?
set -e
export RELEASE_TEST_INCLUDE_PUSH_CONFIG="true"

if (( status == 0 )); then
  printf 'error: production release accepted an APK without its configured MIP-05 values\n%s\n' "$output" >&2
  exit 1
fi
if [[ "$output" != *"does not contain the configured MIP-05"* ]]; then
  printf 'error: missing packaged MIP-05 config failure was not actionable\n%s\n' "$output" >&2
  exit 1
fi

: > "$RELEASE_TEST_AAPT_LOG"
: > "$RELEASE_TEST_GRADLE_LOG"
: > "$RELEASE_TEST_GRADLE_ARGV_LOG"
: > "$RELEASE_TEST_PROFILE_LOG"
rm -f "$selected_apk"
{
  cd "$FIXTURE_DIR/repo"
  PATH="$FIXTURE_DIR/bin:$PATH" ./scripts/release.sh
} >/dev/null
if grep -Fq -- '-I' "$RELEASE_TEST_GRADLE_LOG"; then
  echo 'error: default release build unexpectedly received a Gradle init script' >&2
  exit 1
fi
assert_exact_gradle_invocations \
  '[":app:assembleProductionZapstoreRelease", "-Pkotlin.compiler.execution.strategy=in-process", "--no-daemon"]'
if ! grep -Fq -- "dump resources $selected_apk" "$RELEASE_TEST_AAPT_LOG"; then
  echo 'error: default release build did not verify its APK resources' >&2
  exit 1
fi
assert_profile_checks "app-production-zapstore-arm64-v8a-release.apk
app-production-zapstore-universal-release.apk"

: > "$RELEASE_TEST_AAPT_LOG"
: > "$RELEASE_TEST_GRADLE_LOG"
: > "$RELEASE_TEST_GRADLE_ARGV_LOG"
rm -f "$FIXTURE_DIR/repo/app/build/outputs/apk/productionZapstore/release"/*.apk
{
  cd "$FIXTURE_DIR/repo"
  GITHUB_SHA="abcdef1234567890" PATH="$FIXTURE_DIR/bin:$PATH" \
    ./scripts/release.sh --flavor production --abi arm64-v8a
} >/dev/null
assert_exact_gradle_invocations \
  '[":app:assembleProductionZapstoreRelease", "-Pandroid.injected.build.abi=arm64-v8a", "-Pandroid.injected.testOnly=false", "-Pkotlin.compiler.execution.strategy=in-process", "--no-daemon"]'

: > "$RELEASE_TEST_AAPT_LOG"
: > "$RELEASE_TEST_GRADLE_LOG"
: > "$RELEASE_TEST_GRADLE_ARGV_LOG"
: > "$RELEASE_TEST_PROFILE_LOG"
rm -f "$FIXTURE_DIR/repo/app/build/outputs/apk/productionZapstore/release"/*.apk \
  "$FIXTURE_DIR/repo/app/build/outputs/apk/stagingZapstore/release"/*.apk
{
  cd "$FIXTURE_DIR/repo"
  WHITENOISE_STAGING_KEYSTORE_PATH="$FIXTURE_DIR/release.p12" \
    WHITENOISE_STAGING_KEY_ALIAS="staging" \
    WHITENOISE_STAGING_KEYSTORE_PASSWORD="password" \
    WHITENOISE_STAGING_KEY_PASSWORD="password" \
    GITHUB_SHA="abcdef1234567890" \
    PATH="$FIXTURE_DIR/bin:$PATH" \
    ./scripts/release.sh --flavor all --abi arm64-v8a
} >/dev/null
assert_exact_gradle_invocations \
  '[":app:assembleProductionZapstoreRelease", "-Pandroid.injected.build.abi=arm64-v8a", "-Pandroid.injected.testOnly=false", "-Pkotlin.compiler.execution.strategy=in-process", "--no-daemon"]' \
  '[":app:assembleStagingZapstoreRelease", "-Pandroid.injected.build.abi=arm64-v8a", "-Pandroid.injected.testOnly=false", "-Pkotlin.compiler.execution.strategy=in-process", "--no-daemon"]'

build_date="$(sed -n 's/.*-release-\(.*\)-abcdef1\.apk$/\1/p' "$RELEASE_TEST_PROFILE_LOG" | head -1)"
assert_profile_checks "whitenoise-production-v8a-release-$build_date-abcdef1.apk
whitenoise-staging-v8a-release-$build_date-abcdef1.apk"

if output="$({
  cd "$FIXTURE_DIR/repo"
  RELEASE_TEST_BAD_PROFILE=universal PATH="$FIXTURE_DIR/bin:$PATH" ./scripts/release.sh
} 2>&1)" || [[ "$output" != *"Bad install-time Baseline Profile"* ]]; then
  printf 'error: a bad install-time profile did not stop the release\n%s\n' "$output" >&2
  exit 1
fi

if {
  cd "$FIXTURE_DIR/repo"
  PATH="$FIXTURE_DIR/bin:$PATH" ./scripts/release.sh --abi universal \
    --gradle-init-script ""
} >/dev/null 2>&1; then
  echo 'error: empty Gradle init-script operand was accepted' >&2
  exit 1
fi

ln -s "$FIXTURE_DIR/compact.gradle" "$FIXTURE_DIR/compact-link.gradle"
if {
  cd "$FIXTURE_DIR/repo"
  PATH="$FIXTURE_DIR/bin:$PATH" ./scripts/release.sh --abi universal \
    --gradle-init-script "$FIXTURE_DIR/compact-link.gradle"
} >/dev/null 2>&1; then
  echo 'error: symlink Gradle init script was accepted' >&2
  exit 1
fi

printf 'release.sh universal ABI regression test passed\n'
