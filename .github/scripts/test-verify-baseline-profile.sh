#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
verify_script="$repo_root/scripts/verify-baseline-profile.sh"
tmp_dir="$(mktemp -d)"
trap 'rm -rf "$tmp_dir"' EXIT

# A stand-in APK only needs the two compiled profile entries in its ZIP table.
python3 - "$tmp_dir/app.apk" <<'PY'
import sys, zipfile
with zipfile.ZipFile(sys.argv[1], "w") as apk:
    apk.writestr("assets/dexopt/baseline.prof", b"prof")
    apk.writestr("assets/dexopt/baseline.profm", b"profm")
PY

# A small committed profile pair stands in for app/src/main/generated/baselineProfiles.
export GENERATED_PROFILE_DIR="$tmp_dir/generated"
mkdir -p "$GENERATED_PROFILE_DIR"
printf '%s\n' 'Lexample/App;' 'HSPLexample/App;->launch()V' 'HLexample/App;->open()V' \
  >"$GENERATED_PROFILE_DIR/baseline-prof.txt"
printf '%s\n' 'Lexample/App;' 'SPLexample/App;->launch()V' >"$GENERATED_PROFILE_DIR/startup-prof.txt"

# The hand-written rules stand in for app/src/main/baseline-prof.txt.
export WRITTEN_PROFILE="$tmp_dir/written.txt"
printf '%s\n' '# A comment is not a rule.' '  # Nor is an indented one.' '  ' 'HPLexample/chat/*;->**(**)**' >"$WRITTEN_PROFILE"

# AGP merges the app profiles with library rules and may combine flags.
printf '%s\n' 'Lexample/Library;' 'Lexample/App;' 'HSPLexample/App;->launch()V' 'HLexample/App;->open()V' \
  'HSPLexample/chat/*;->**(**)**' >"$tmp_dir/complete.txt"
# A build that stopped reading the hand-written file still merges the generated profile.
grep -v 'example/chat' "$tmp_dir/complete.txt" >"$tmp_dir/generated-only.txt"
# Dropping only `H` from a hand-written or generated rule leaves its methods uncompiled.
sed 's#^HSPLexample/chat#SPLexample/chat#' "$tmp_dir/complete.txt" >"$tmp_dir/cold-written.txt"
sed 's#^HLexample/App#PLexample/App#' "$tmp_dir/complete.txt" >"$tmp_dir/cold-generated.txt"
printf '%s\n' 'Lexample/Library;' 'HSPLexample/Library;->load()V' >"$tmp_dir/library-only.txt"
# A stub naming only the app class must not pass for the whole profile.
printf '%s\n' 'Lexample/Library;' 'Lexample/App;' >"$tmp_dir/stub.txt"
# An empty merged profile has no rules at all, so it cannot hold the app's.
: >"$tmp_dir/empty.txt"
# Blank lines alone are as empty as a zero-byte file.
printf '\n\n' >"$tmp_dir/blank.txt"

expect_success() {
  if ! bash "$verify_script" "$@" >/dev/null; then
    echo "Expected verifier to pass: $*" >&2
    exit 1
  fi
}

expect_failure() {
  if bash "$verify_script" "$@" >/dev/null 2>&1; then
    echo "Expected verifier to fail: $*" >&2
    exit 1
  fi
}

expect_success "$tmp_dir/app.apk"
expect_success "$tmp_dir/app.apk" "$tmp_dir/complete.txt"
# Library rules alone still produce the compiled assets, so only the merged
# text profile shows that the app's own profile was left out.
expect_failure "$tmp_dir/app.apk" "$tmp_dir/library-only.txt"
expect_failure "$tmp_dir/app.apk" "$tmp_dir/generated-only.txt"
expect_failure "$tmp_dir/app.apk" "$tmp_dir/cold-written.txt"
expect_failure "$tmp_dir/app.apk" "$tmp_dir/cold-generated.txt"
expect_failure "$tmp_dir/app.apk" "$tmp_dir/stub.txt"
expect_failure "$tmp_dir/app.apk" "$tmp_dir/empty.txt"
expect_failure "$tmp_dir/app.apk" "$tmp_dir/blank.txt"
expect_failure "$tmp_dir/app.apk" "$tmp_dir/missing.txt"
WRITTEN_PROFILE="$tmp_dir/missing.txt" expect_failure "$tmp_dir/app.apk" "$tmp_dir/complete.txt"

echo "Baseline Profile packaging verifier tests passed"
