#!/usr/bin/env bash
set -euo pipefail

apk_path="${1:?usage: bash scripts/verify-baseline-profile.sh <apk-path> [merged-art-profile]}"
merged_profile="${2:-}"
script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
generated_dir="${GENERATED_PROFILE_DIR:-$script_dir/../app/src/main/generated/baselineProfiles}"
written_profile="${WRITTEN_PROFILE:-$script_dir/../app/src/main/baseline-prof.txt}"

require_command() {
  if ! command -v "$1" >/dev/null 2>&1; then
    echo "Missing required host command: $1" >&2
    exit 1
  fi
}

if [[ ! -f "$apk_path" ]]; then
  echo "APK not found: $apk_path" >&2
  exit 1
fi

bash "$script_dir/verify-generated-profiles.sh" "$generated_dir"

if command -v apkanalyzer >/dev/null 2>&1; then
  # apkanalyzer lists entries from the archive root ("/assets/..."), unlike the ZIP table.
  profile_entries="$(apkanalyzer files list "$apk_path" | sed 's#^/##')"
else
  require_command unzip
  profile_entries="$(unzip -Z1 "$apk_path")"
fi

for required_entry in assets/dexopt/baseline.prof assets/dexopt/baseline.profm; do
  if ! grep -Fxq "$required_entry" <<<"$profile_entries"; then
    echo "Missing compiled Baseline Profile asset: $required_entry" >&2
    exit 1
  fi
done

# Android reads its own copy while installing, and ignores one that does not match the DEX files.
require_command python3
python3 "$script_dir/verify_install_profile.py" "$apk_path"
# The app loads the classes of the same profile in the background, and ignores names that it cannot find.
python3 "$script_dir/verify_screen_classes.py" "$apk_path"

# The compiled assets exist even when only library rules were merged, so a
# variant that silently drops the app's own profile passes the check above.
# The merged text profile shows whether the app's rules actually went in: every
# rule identity of the generated and hand-written profiles must be present, so a
# stale, truncated or stub profile fails as well as a missing one. Merging may
# add flags, but a rule that loses `H` no longer compiles its methods.
if [[ -n "$merged_profile" ]]; then
  if [[ ! -f "$merged_profile" ]]; then
    echo "Merged ART profile not found: $merged_profile" >&2
    exit 1
  fi
  if [[ ! -s "$merged_profile" ]]; then
    echo "Merged ART profile is empty: $merged_profile" >&2
    exit 1
  fi
  if [[ ! -s "$written_profile" ]]; then
    echo "Hand-written Baseline Profile not found or empty: $written_profile" >&2
    exit 1
  fi
  # Tell the inputs apart by name: NR == FNR would treat the committed profile
  # as merged input whenever the first file has no records.
  missing="$(awk '
    { gsub(/^[ \t]+|[ \t\r]+$/, "") }
    /^#/ || !length($0) { next }
    { rule = $0; sub(/^[HSP]+/, "", rule); hot = /^[SP]*H/ }
    FILENAME == ARGV[1] { merged[rule] = merged[rule] || hot; next }
    !(rule in merged) || (hot && !merged[rule]) { count++; if (!first) first = $0 }
    END { if (count) print count " rules missing or no longer hot, first: " first }
  ' "$merged_profile" "$generated_dir/baseline-prof.txt" "$written_profile")"
  if [[ -n "$missing" ]]; then
    echo "Merged ART profile lacks the committed Baseline Profile ($missing): $merged_profile" >&2
    exit 1
  fi
  echo "Verified every committed Baseline Profile rule in $merged_profile"
fi

echo "Verified Baseline Profile assets in $apk_path"
