#!/usr/bin/env bash
set -euo pipefail

apk=${1:?staging APK path is required}
script_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)

# The measured growth budget replaces the old flat 100 MiB ceiling. It does
# not establish the media transport's true maximum; see docs/apk-size-budgets.md.
python3 "$script_dir/check-apk-size-budget.py" "$apk" --flavor staging

[[ $(apkanalyzer manifest application-id "$apk") == dev.ipf.whitenoise.android.staging ]]
binary_manifest=$(apkanalyzer manifest print "$apk")
grep -Fq 'android:extractNativeLibs="true"' <<< "$binary_manifest"

python3 - "$apk" <<'PY'
import re
import sys
import zipfile

path = sys.argv[1]
with zipfile.ZipFile(path) as archive:
    # The budget checker has already verified that every entry is readable.
    native = [
        item
        for item in archive.infolist()
        if re.fullmatch(r"lib/[^/]+/[^/]+\.so", item.filename)
    ]
    abis = {item.filename.split("/", 2)[1] for item in native}
    if not native or abis != {"arm64-v8a"}:
        raise SystemExit("Staging APK must contain only arm64-v8a native libraries.")
    if any(item.compress_type == zipfile.ZIP_STORED for item in native):
        raise SystemExit("Staging APK contains an uncompressed native library.")
PY

printf 'staging APK budget, integrity and transport packaging verified: %s\n' "$apk"
