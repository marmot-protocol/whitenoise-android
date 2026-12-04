#!/usr/bin/env bash
# Download the exact candidate artifacts the publisher selected, check their
# digests and unpack them into DIR/CHANNEL.
#
# Usage: download-pr-preview-candidates.sh SELECTION DIR
#   SELECTION is "stable=ID:sha256:HEX" with an optional ",isolated=ID:sha256:HEX",
#   as printed by `verify-pr-preview-request.py select-artifacts`.
# Artifacts are fetched by immutable ID, never by name, so a same-named
# artifact from another attempt of the builder run cannot be substituted.
set -euo pipefail

selection=${1:?selection required}
destination=${2:?destination required}
verifier="$(cd "$(dirname "$0")" && pwd)/verify-pr-preview-request.py"
entry='[1-9][0-9]*:sha256:[0-9a-f]{64}'
if [[ ! "$selection" =~ ^stable=${entry}(,isolated=${entry})?$ ]]; then
  printf 'Unexpected candidate selection: %s\n' "$selection" >&2
  exit 1
fi

work=$(mktemp -d "${RUNNER_TEMP:-/tmp}/pr-preview-download.XXXXXX")
trap 'rm -rf "$work"' EXIT
IFS=, read -ra entries <<< "$selection"
for item in "${entries[@]}"; do
  channel=${item%%=*}
  artifact=${item#*=}
  gh api "repos/${GITHUB_REPOSITORY}/actions/artifacts/${artifact%%:*}/zip" > "$work/$channel.zip"
  python3 -I "$verifier" extract "$work/$channel.zip" "${artifact#*:}" "$destination/$channel"
done
