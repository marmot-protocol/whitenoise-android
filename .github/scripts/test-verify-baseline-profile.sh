#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
verify_script="$repo_root/scripts/verify-baseline-profile.sh"
tmp_dir="$(mktemp -d)"
trap 'rm -rf "$tmp_dir"' EXIT

# Stand-in APKs hold the compiled profile entries, two small DEX files and the profile that
# Android reads while installing. Each bad APK differs from app.apk in one way.
python3 - "$tmp_dir" <<'PY'
import struct, sys, zipfile, zlib

ASSET = "assets/art-profile/baseline.prof"

def dex(types, methods, tail):
    data = bytearray(0x70)
    struct.pack_into("<I", data, 0x40, types)
    struct.pack_into("<I", data, 0x58, methods)
    return bytes(data) + tail

def profile(dexes, version=b"015", compressed=True, methods=b"methods"):
    body = struct.pack("<H", len(dexes))
    for name, data in dexes.items():
        counts = (struct.unpack_from("<I", data, at)[0] for at in (0x40, 0x58))
        key = name.encode()
        body += struct.pack("<IIIH", zlib.crc32(data), *counts, len(key)) + key
    # DEX files, classes and methods, in that order.
    table, content = struct.pack("<I", 3), b""
    for kind, data in ((0, body), (2, b"classes"), (3, methods)):
        stored = zlib.compress(data) if compressed and data else data
        table += struct.pack("<4I", kind, 60 + len(content), len(stored), len(data) if compressed else 0)
        content += stored
    return b"pro\0" + version + b"\0" + table + content

def write(name, asset, dexes):
    with zipfile.ZipFile(f"{sys.argv[1]}/{name}.apk", "w") as apk:
        apk.writestr("assets/dexopt/baseline.prof", b"prof")
        apk.writestr("assets/dexopt/baseline.profm", b"profm")
        for path, data in dexes.items():
            apk.writestr(path, data)
        if asset is not None:
            apk.writestr(ASSET, asset)

shipped = {"classes.dex": dex(3, 5, b"one"), "classes2.dex": dex(2, 4, b"two")}
good = profile(shipped)
write("app", good, shipped)
write("app-uncompressed-section", profile(shipped, compressed=False), shipped)
write("no-install-profile", None, shipped)
write("old-format", profile(shipped, version=b"010"), shipped)
write("truncated-table", good[:20], shipped)
# The DEX records still match, but the methods at the end are cut off, missing or damaged.
write("truncated-methods", good[:-4], shipped)
write("no-methods", profile(shipped, methods=b""), shipped)
write("wrong-method-size", good[:56] + struct.pack("<I", 99) + good[60:], shipped)
write("damaged-methods", good[:-4] + b"\0\0\0\0", shipped)
# The profile of an earlier build: same names and counts, one DEX file with other bytes.
write("stale-dex", good, {**shipped, "classes2.dex": dex(2, 4, b"TWO")})
write("missing-dex", good, {"classes.dex": shipped["classes.dex"]})
write("no-main-dex", profile({"classes2.dex": shipped["classes2.dex"]}), shipped)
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

# Each APK must fail for its own reason, not for some other defect in the fixture.
expect_bad_install_profile() {
  local output
  if output="$(bash "$verify_script" "$tmp_dir/$1.apk" 2>&1)"; then
    echo "Expected verifier to fail: $1.apk" >&2
    exit 1
  fi
  if [[ "$output" != *"$2"* ]]; then
    echo "Expected '$2' for $1.apk, got: $output" >&2
    exit 1
  fi
}

expect_success "$tmp_dir/app.apk"
expect_success "$tmp_dir/app.apk" "$tmp_dir/complete.txt"
expect_success "$tmp_dir/app-uncompressed-section.apk"
# Android skips each of these without an error, so the app would install uncompiled.
expect_bad_install_profile no-install-profile "missing from the APK"
expect_bad_install_profile old-format "wrong profile format"
expect_bad_install_profile truncated-table "requires a buffer"
expect_bad_install_profile truncated-methods "section 3 is cut off"
expect_bad_install_profile no-methods "the profile lists no methods"
expect_bad_install_profile wrong-method-size "section 3 has 7 bytes, expected 99"
expect_bad_install_profile damaged-methods "incorrect data check"
expect_bad_install_profile stale-dex "compiled for a different classes2.dex"
expect_bad_install_profile missing-dex "names classes2.dex, which is not in the APK"
expect_bad_install_profile no-main-dex "does not cover classes.dex"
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
