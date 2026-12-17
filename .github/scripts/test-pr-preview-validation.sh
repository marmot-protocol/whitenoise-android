#!/usr/bin/env bash
set -euo pipefail

script_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
verifier="$script_dir/verify-pr-preview-candidates.sh"
signer="$script_dir/sign-pr-preview-candidates.sh"
stager="$script_dir/stage-signed-pr-preview-candidates.sh"
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

fake_bin="$tmp/bin"
mkdir -p "$fake_bin"

cat > "$fake_bin/apkanalyzer" <<'FAKE_ANALYZER'
#!/usr/bin/env bash
set -euo pipefail
command=${2:?manifest command is required}
apk=${3:?apk is required}
channel=$(basename "$(dirname "$apk")")
case "$command" in
  application-id)
    if [[ "${FAKE_BAD_PACKAGE:-}" == "$channel" ]]; then
      printf 'invalid.preview.package\n'
    elif [[ "$channel" == stable ]]; then
      printf 'dev.ipf.whitenoise.android.preview\n'
    else
      printf 'dev.ipf.whitenoise.android.preview.pr%s\n' "$PR_NUMBER"
    fi
    ;;
  version-code) printf '%s\n' "${FAKE_VERSION_CODE:-2000000000}" ;;
  version-name) printf '%s\n' "${FAKE_VERSION_NAME:-2026.8.6-preview-pr${PR_NUMBER}-${HEAD_SHA:0:7}}" ;;
  print)
    attributes="android:extractNativeLibs=\"${FAKE_EXTRACT_NATIVE_LIBS:-true}\""
    # Only the channel named by FAKE_TEST_ONLY_CHANNEL carries the attribute, so a
    # fixture can prove one channel's manifest is rejected on its own.
    if [[ "${FAKE_TEST_ONLY_CHANNEL:-}" == "$channel" ]]; then
      attributes="$attributes android:testOnly=\"${FAKE_TEST_ONLY_VALUE:-true}\""
    fi
    printf '<application %s />\n' "$attributes"
    ;;
  *) exit 64 ;;
esac
FAKE_ANALYZER

cat > "$fake_bin/zipinfo" <<'FAKE_ZIPINFO'
#!/usr/bin/env bash
set -euo pipefail
case "${1:-}" in
  -t) [[ "${FAKE_INVALID_ZIP:-false}" != true ]] ;;
  -1)
    printf 'AndroidManifest.xml\nlib/%s/libmarmot.so\n' "${FAKE_ABI:-arm64-v8a}"
    ;;
  -l)
    method=${FAKE_NATIVE_COMPRESSION:-defN}
    printf '%s\n' \
      "-rw-r--r--  2.0 unx ${FAKE_EXPANDED_BYTES:-1024} b- 512 defN 80-Jan-01 00:00 AndroidManifest.xml" \
      "-rw-r--r--  2.0 unx 1024 b- 512 $method 80-Jan-01 00:00 lib/arm64-v8a/libmarmot.so"
    ;;
  *) exit 64 ;;
esac
FAKE_ZIPINFO
chmod +x "$fake_bin/apkanalyzer" "$fake_bin/zipinfo"

export PR_NUMBER=2468
export HEAD_SHA=abcdef0123456789abcdef0123456789abcdef01
export BUILD_RUN_NUMBER=73

make_candidates() {
  local root=$1
  rm -rf "$root"
  for channel in stable isolated; do
    mkdir -p "$root/$channel"
    printf 'valid candidate %s\n' "$channel" > "$root/$channel/preview.apk"
    (cd "$root/$channel" && sha256sum preview.apk > SHA256SUMS)
    printf '%s\n' \
      "pr_number=$PR_NUMBER" \
      "channel=$channel" \
      "head_sha=$HEAD_SHA" \
      "run_number=$BUILD_RUN_NUMBER" > "$root/$channel/provenance.env"
  done
}

expect_rejection() {
  local label=$1
  shift
  if "$@" >/dev/null 2>&1; then
    printf 'Expected rejection: %s\n' "$label" >&2
    exit 1
  fi
}

candidates="$tmp/candidates"
make_candidates "$candidates"
PATH="$fake_bin:$PATH" "$verifier" "$candidates" >/dev/null

expect_rejection 'wrong package' env PATH="$fake_bin:$PATH" FAKE_BAD_PACKAGE=stable "$verifier" "$candidates"
expect_rejection 'wrong version code' env PATH="$fake_bin:$PATH" FAKE_VERSION_CODE=7 "$verifier" "$candidates"
expect_rejection 'wrong PR/SHA version name' env PATH="$fake_bin:$PATH" FAKE_VERSION_NAME=wrong "$verifier" "$candidates"
expect_rejection 'wrong ABI' env PATH="$fake_bin:$PATH" FAKE_ABI=x86_64 "$verifier" "$candidates"
expect_rejection 'native extraction disabled' env PATH="$fake_bin:$PATH" FAKE_EXTRACT_NATIVE_LIBS=false "$verifier" "$candidates"
expect_rejection 'test-only stable candidate' env PATH="$fake_bin:$PATH" FAKE_TEST_ONLY_CHANNEL=stable "$verifier" "$candidates"
expect_rejection 'test-only isolated candidate' env PATH="$fake_bin:$PATH" FAKE_TEST_ONLY_CHANNEL=isolated "$verifier" "$candidates"
expect_rejection 'unrecognised test-only value' env PATH="$fake_bin:$PATH" FAKE_TEST_ONLY_CHANNEL=stable FAKE_TEST_ONLY_VALUE=0xffffffff "$verifier" "$candidates"
# An explicit android:testOnly="false" is the normal installable contract; the
# baseline run above already covers the attribute being absent entirely.
env PATH="$fake_bin:$PATH" FAKE_TEST_ONLY_CHANNEL=stable FAKE_TEST_ONLY_VALUE=false "$verifier" "$candidates" >/dev/null
env PATH="$fake_bin:$PATH" FAKE_TEST_ONLY_CHANNEL=isolated FAKE_TEST_ONLY_VALUE=false "$verifier" "$candidates" >/dev/null
expect_rejection 'uncompressed native library' env PATH="$fake_bin:$PATH" FAKE_NATIVE_COMPRESSION=stor "$verifier" "$candidates"
expect_rejection 'invalid ZIP' env PATH="$fake_bin:$PATH" FAKE_INVALID_ZIP=true "$verifier" "$candidates"

printf 'head_sha=wrong\n' >> "$candidates/stable/provenance.env"
expect_rejection 'tampered provenance' env PATH="$fake_bin:$PATH" "$verifier" "$candidates"
make_candidates "$candidates"
cp "$candidates/stable/preview.apk" "$candidates/stable/extra.apk"
expect_rejection 'multiple APKs' env PATH="$fake_bin:$PATH" "$verifier" "$candidates"
make_candidates "$candidates"
# Use the size of the stable candidate that the publisher rejected in #5335.
truncate -s 67982063 "$candidates/stable/preview.apk"
(cd "$candidates/stable" && sha256sum preview.apk > SHA256SUMS)
truncate -s 83886080 "$candidates/isolated/preview.apk"
(cd "$candidates/isolated" && sha256sum preview.apk > SHA256SUMS)
PATH="$fake_bin:$PATH" "$verifier" "$candidates" >/dev/null

truncate -s 83886081 "$candidates/isolated/preview.apk"
(cd "$candidates/isolated" && sha256sum preview.apk > SHA256SUMS)
if PATH="$fake_bin:$PATH" "$verifier" "$candidates" >"$tmp/oversized-apk.log" 2>&1; then
  printf 'Expected rejection: oversized APK\n' >&2
  exit 1
fi
grep -Fxq 'Preview isolated APK is 83886081 bytes, exceeding the 83886080-byte limit.' "$tmp/oversized-apk.log"
make_candidates "$candidates"
expect_rejection 'oversized expanded APK' env PATH="$fake_bin:$PATH" FAKE_EXPANDED_BYTES=536870913 "$verifier" "$candidates"

android_home="$tmp/android"
mkdir -p "$android_home/build-tools/1"
cat > "$android_home/build-tools/1/apksigner" <<'FAKE_APKSIGNER'
#!/usr/bin/env bash
set -euo pipefail
case "$1" in
  sign)
    output=
    input=${!#}
    while (( $# )); do
      if [[ "$1" == --out ]]; then output=$2; break; fi
      shift
    done
    cp "$input" "$output"
    ;;
  verify)
    cert_digest=${FAKE_CERT_DIGEST:-aabbccddaabbccddaabbccddaabbccddaabbccddaabbccddaabbccddaabbccdd}
    if [[ "${FAKE_LEGACY_CERT_OUTPUT:-false}" == true ]]; then
      printf 'Signer #1 certificate SHA-256 digest: %s\n' "$cert_digest"
    else
      printf 'V3.0 Signer: certificate SHA-256 digest: %s\n' "$cert_digest"
    fi
    if [[ "${FAKE_SECOND_SIGNER:-false}" == true ]]; then
      printf 'Signer #2 certificate SHA-256 digest: aabbccddaabbccddaabbccddaabbccddaabbccddaabbccddaabbccddaabbccdd\n'
    fi
    ;;
  *) exit 64 ;;
esac
FAKE_APKSIGNER
chmod +x "$android_home/build-tools/1/apksigner"

make_candidates "$candidates"
export ANDROID_HOME="$android_home"
export PR_PREVIEW_KEYSTORE_PASSWORD=test
export PR_PREVIEW_KEY_ALIAS=test
export PR_PREVIEW_KEY_PASSWORD=test
expected_cert_digest=aabbccddaabbccddaabbccddaabbccddaabbccddaabbccddaabbccddaabbccdd
export PR_PREVIEW_CERT_SHA256=$expected_cert_digest
"$signer" "$candidates" "$tmp/signed" "$tmp/test.p12"
"$stager" "$tmp/signed" "$candidates" "$tmp/signed-check"
for channel in stable isolated; do
  checksum_path=$(awk '{print $2}' "$tmp/signed-check/$channel/SHA256SUMS")
  [[ "$checksum_path" == "whitenoise-pr-${PR_NUMBER}-${channel}.apk" ]]
done
PATH="$fake_bin:$PATH" "$verifier" "$tmp/signed-check" >/dev/null
# The signed pass repeats the test-only assertion, so a test-only APK cannot
# reach the release-asset publisher even if it slipped past the candidate pass.
expect_rejection 'test-only stable signed output' env PATH="$fake_bin:$PATH" FAKE_TEST_ONLY_CHANNEL=stable "$verifier" "$tmp/signed-check"
expect_rejection 'test-only isolated signed output' env PATH="$fake_bin:$PATH" FAKE_TEST_ONLY_CHANNEL=isolated "$verifier" "$tmp/signed-check"
rm -rf "$tmp/signed-check"
rm -rf "$tmp/signed"

FAKE_LEGACY_CERT_OUTPUT=true "$signer" "$candidates" "$tmp/signed" "$tmp/test.p12"
rm -rf "$tmp/signed"

keytool_fingerprint=$(printf '%s' "$expected_cert_digest" |
  sed -E 's/(..)/\1:/g; s/:$//; y/abcdef/ABCDEF/')
export PR_PREVIEW_CERT_SHA256="SHA256: $keytool_fingerprint"
"$signer" "$candidates" "$tmp/signed" "$tmp/test.p12"
rm -rf "$tmp/signed"

export PR_PREVIEW_CERT_SHA256=$expected_cert_digest
wrong_cert_digest=deadbeefdeadbeefdeadbeefdeadbeefdeadbeefdeadbeefdeadbeefdeadbeef
expect_rejection 'wrong signing certificate' env FAKE_CERT_DIGEST="$wrong_cert_digest" "$signer" "$candidates" "$tmp/signed" "$tmp/test.p12"
rm -rf "$tmp/signed"
expect_rejection 'multiple signing certificates' env FAKE_SECOND_SIGNER=true "$signer" "$candidates" "$tmp/signed" "$tmp/test.p12"
rm -rf "$tmp/signed"
expect_rejection 'malformed expected fingerprint' env PR_PREVIEW_CERT_SHA256=not-a-fingerprint "$signer" "$candidates" "$tmp/signed" "$tmp/test.p12"

# A default stable-only build must still validate, sign and stage without isolated artifacts.
make_candidates "$candidates"
rm -rf "$candidates/isolated" "$tmp/signed" "$tmp/signed-check"
PATH="$fake_bin:$PATH" "$verifier" "$candidates" >/dev/null
"$signer" "$candidates" "$tmp/signed" "$tmp/test.p12"
"$stager" "$tmp/signed" "$candidates" "$tmp/signed-check"
PATH="$fake_bin:$PATH" "$verifier" "$tmp/signed-check" >/dev/null
[[ ! -e "$tmp/signed/isolated" ]]

printf 'preview validation fixtures: passed\n'
