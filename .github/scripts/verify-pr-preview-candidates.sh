#!/usr/bin/env bash
set -euo pipefail

root=${1:?candidate root is required}
: "${PR_NUMBER:?PR_NUMBER is required}"
: "${HEAD_SHA:?HEAD_SHA is required}"
: "${BUILD_RUN_NUMBER:?BUILD_RUN_NUMBER is required}"

expected_version=2000000000
expected_sha=${HEAD_SHA:0:7}
max_apk_bytes=$((80 * 1024 * 1024))
max_expanded_bytes=536870912

# Fails the run when a channel's binary manifest declares android:testOnly with
# anything other than an explicit false. Android restricts test-only APKs to ADB
# installs, so such an artifact can never satisfy the preview link's
# tap-to-install/update contract, and an unrecognised value fails closed.
reject_test_only() {
  local channel=$1 manifest=$2 value
  while IFS= read -r value; do
    [[ -n "$value" ]] || continue
    case "$value" in
      false | 0x0 | 0) ;;
      *)
        printf 'Preview %s APK is packaged test-only (android:testOnly="%s").\n' \
          "$channel" "$value" >&2
        exit 1
        ;;
    esac
  done < <(grep -oE 'android:testOnly="[^"]*"' <<< "$manifest" | sed -E 's/^[^"]*"(.*)"$/\1/')
}

for channel in stable isolated; do
  [[ "$channel" != isolated || -d "$root/$channel" ]] || continue
  dir="$root/$channel"
  test -d "$dir"
  (cd "$dir" && sha256sum --check SHA256SUMS)

  # provenance.env is data produced by untrusted code: compare exact expected
  # lines instead of sourcing it.
  grep -Fx "pr_number=$PR_NUMBER" "$dir/provenance.env"
  grep -Fx "channel=$channel" "$dir/provenance.env"
  grep -Fx "head_sha=$HEAD_SHA" "$dir/provenance.env"
  grep -Fx "run_number=$BUILD_RUN_NUMBER" "$dir/provenance.env"
  [[ $(wc -l < "$dir/provenance.env") -eq 4 ]]

  mapfile -t apks < <(find "$dir" -maxdepth 1 -type f -name '*.apk' -print)
  if (( ${#apks[@]} != 1 )); then
    printf 'Expected exactly one %s candidate, found %d\n' "$channel" "${#apks[@]}" >&2
    exit 1
  fi
  apk_bytes=$(stat -c '%s' "${apks[0]}")
  if (( apk_bytes > max_apk_bytes )); then
    printf 'Preview %s APK is %d bytes, exceeding the %d-byte limit.\n' \
      "$channel" "$apk_bytes" "$max_apk_bytes" >&2
    exit 1
  fi
  zipinfo -t "${apks[0]}" >/dev/null
  [[ $(zipinfo -1 "${apks[0]}" | wc -l) -le 50000 ]]
  expanded_bytes=$(zipinfo -l "${apks[0]}" | awk '$1 ~ /^[-dl]/ { total += $4 } END { print total + 0 }')
  [[ "$expanded_bytes" -le "$max_expanded_bytes" ]]

  if [[ "$channel" == stable ]]; then
    expected_package=dev.ipf.whitenoise.android.preview
  else
    expected_package="dev.ipf.whitenoise.android.preview.pr${PR_NUMBER}"
  fi

  actual_package=$(apkanalyzer manifest application-id "${apks[0]}")
  actual_version=$(apkanalyzer manifest version-code "${apks[0]}")
  actual_version_name=$(apkanalyzer manifest version-name "${apks[0]}")
  binary_manifest=$(apkanalyzer manifest print "${apks[0]}")
  [[ "$actual_package" == "$expected_package" ]]
  [[ "$actual_version" == "$expected_version" ]]
  [[ "$actual_version_name" == *"preview-pr${PR_NUMBER}-${expected_sha}"* ]]
  grep -Fq 'android:extractNativeLibs="true"' <<< "$binary_manifest"
  reject_test_only "$channel" "$binary_manifest"
  mapfile -t native_abis < <(zipinfo -1 "${apks[0]}" | sed -nE 's#^lib/([^/]+)/.+#\1#p' | sort -u)
  (( ${#native_abis[@]} == 1 ))
  [[ "${native_abis[0]}" == "arm64-v8a" ]]
  if zipinfo -l "${apks[0]}" |
    awk '$NF ~ /^lib\/.*\.so$/ && $7 == "stor" { found=1 } END { exit(found ? 0 : 1) }'; then
    printf 'Preview APK contains an uncompressed native library.\n' >&2
    exit 1
  fi
done
