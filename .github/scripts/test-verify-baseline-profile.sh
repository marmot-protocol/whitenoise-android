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
CLASS_LIST = "assets/screen-classes.txt"
LISTED = "dev.ipf.whitenoise.android.MainActivity\nexample.Library\n"

# The tables hold two names, then the name of each type, then the class of each method.
# Type 0 has the first name and method number app_method. Every other type has the second name.
# The first types are defined, two of them by default. With initializer=True type 1 has a static one, and type 0 can
# extend type 1.
def dex(types, methods, tail, first=b"Ldev/ipf/whitenoise/android/MainActivity;", app_method=1,
        initializer=False, extends=False, defined=2):
    names = [first, b"Lexample/Library;", b"<clinit>"]
    text = b"".join(bytes([len(name)]) + name + b"\0" for name in names)
    at_types = 0x70 + 4 * len(names)
    at_methods = at_types + 4 * types
    at_classes = at_methods + 8 * methods
    at_text = at_classes + 32 * defined
    data = bytearray(0x70)
    for at, value in ((0x3C, 0x70), (0x40, types), (0x44, at_types), (0x58, methods), (0x5C, at_methods),
                      (0x60, defined), (0x64, at_classes)):
        struct.pack_into("<I", data, at, value)
    data += struct.pack("<3I", at_text, at_text + len(first) + 2, at_text + len(first) + 2 + len(names[1]) + 2)
    data += b"".join(struct.pack("<I", min(index, 1)) for index in range(types))
    data += b"".join(struct.pack("<2HI", index != app_method, 0, 2 * (initializer and index != app_method))
                     for index in range(methods))
    data += b"".join(struct.pack("<8I", index, 0, parent, 0, 0, 0, 0, 0)
                     for index, parent in enumerate((1 if extends else 0xFFFFFFFF, 0xFFFFFFFF)[:defined]))
    return bytes(data) + text + tail

# A class record is a DEX file number, a count and that many index steps.
def class_record(dex, *steps):
    return struct.pack(f"<{2 + len(steps)}H", dex, len(steps), *steps)

# A method record is a DEX file number, its size, flags (7: hot, startup and later), one bit per
# method for each flag but hot, and an index step with an empty inline cache for each hot method.
def method_record(dex, count, *steps, cache=0, flags=7):
    size = bin(flags & ~1).count("1") * count
    bits = ((1 << size) - 1).to_bytes((size + 7) // 8, "little")
    hot = b"".join(struct.pack("<2H", step, cache) for step in steps)
    return struct.pack("<HIH", dex, 2 + len(bits) + len(hot), flags) + bits + hot

CLASSES = class_record(0, 0, 2) + class_record(1, 1)
METHODS = method_record(0, 5, 1, 3) + method_record(1, 4, 3)

def profile(dexes, version=b"015", compressed=True, classes=CLASSES, methods=METHODS, tail=b"", stale=None, extra=()):
    listed = [*(stale or {}).items(), *dexes.items()]
    body = struct.pack("<H", len(listed))
    for name, data in listed:
        counts = (struct.unpack_from("<I", data, at)[0] for at in (0x40, 0x58))
        key = name.encode()
        body += struct.pack("<IIIH", zlib.crc32(data), *counts, len(key)) + key
    body += tail
    # DEX files, any extra sections, classes and methods, in that order.
    parts = ((0, body), *extra, (2, classes), (3, methods))
    table, content = struct.pack("<I", len(parts)), b""
    for kind, data in parts:
        stored = zlib.compress(data) if compressed and data else data
        start = 12 + 16 * len(parts) + len(content)
        table += struct.pack("<4I", kind, start, len(stored), len(data) if compressed else 0)
        content += stored
    return b"pro\0" + version + b"\0" + table + content

# The profile for older Android versions: every DEX file's header, then its hot methods, classes and bits.
def older_profile(dexes, bits=b"\xff\x03"):
    records = {"classes.dex": ((1, 3), (0, 2), bits), "classes2.dex": ((3,), (1,), b"\xff")}
    headers, content = b"", b""
    for name, data in dexes.items():
        hot, classes, flags = records[name]
        key, (count,) = name.encode(), struct.unpack_from("<I", data, 0x58)
        headers += struct.pack("<2H3I", len(key), len(classes), 4 * len(hot), zlib.crc32(data), count) + key
        content += b"".join(struct.pack("<2H", step, 0) for step in hot)
        content += struct.pack(f"<{len(classes)}H", *classes) + flags
    stored = zlib.compress(headers + content)
    return b"pro\x00010\0" + struct.pack("<BII", len(dexes), len(headers + content), len(stored)) + stored

def write(name, asset, dexes, older=None, listed=LISTED):
    with zipfile.ZipFile(f"{sys.argv[1]}/{name}.apk", "w") as apk:
        apk.writestr("assets/dexopt/baseline.prof", older or older_profile(shipped))
        apk.writestr("assets/dexopt/baseline.profm", b"profm")
        for path, data in dexes.items():
            apk.writestr(path, data)
        if asset is not None:
            apk.writestr(ASSET, asset)
        if listed is not None:
            apk.writestr(CLASS_LIST, listed)

shipped = {"classes.dex": dex(3, 5, b"~~R8{one"), "classes2.dex": dex(2, 4, b"two")}
good = profile(shipped)
(at_methods,) = struct.unpack_from("<I", good, 48)
write("app", good, shipped)
write("app-uncompressed-section", profile(shipped, compressed=False), shipped)
write("no-class-list", good, shipped, listed=None)
write("short-class-list", good, shipped, listed="example.Library\n")
write("stale-class-list", good, shipped, listed=LISTED + "example.Removed\n")
write("class-list-twice", good, shipped, listed=LISTED + LISTED)
# Python's splitlines() also splits here, but Android reads both names as one class that does not exist.
write("class-list-other-separator", good, shipped, listed=LISTED.replace("\n", "\u2028", 1))
# The build ends every name with a newline.
write("class-list-cut-off", good, shipped, listed=LISTED.rstrip("\n"))
# The app must not run a static initializer early, neither that of a listed class nor one that it inherits.
own = {**shipped, "classes.dex": dex(3, 5, b"~~R8{one", initializer=True)}
write("initializer-listed", profile(own), own, older_profile(own))
write("initializer-left-out", profile(own), own, older_profile(own), listed="dev.ipf.whitenoise.android.MainActivity\n")
inherited = {name: dex(types, methods, b"~~R8{", initializer=True, extends=True)
             for name, types, methods in (("classes.dex", 3, 5), ("classes2.dex", 2, 4))}
write("inherited-initializer-listed", profile(inherited), inherited, older_profile(inherited),
    listed="dev.ipf.whitenoise.android.MainActivity\n")
# The parent is defined only in a DEX file that has no profiled code, so the profile does not name that file.
child = {name: dex(types, methods, b"~~R8{", extends=True, defined=1)
         for name, types, methods in (("classes.dex", 3, 5), ("classes2.dex", 2, 4))}
for name, initializer in (("parent-in-unnamed-dex", False), ("initializer-in-unnamed-dex", True)):
    parent = dex(2, 4, b"~~R8{", first=b"Lexample/Other;", initializer=initializer)
    write(name, profile(child), {**child, "classes3.dex": parent}, older_profile(child))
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
# The first two entries of the section table change places.
write("dex-section-second", good[:12] + good[28:44] + good[12:28] + good[44:], shipped)
write("dex-section-twice", good[:28] + struct.pack("<I", 0) + good[32:], shipped)
# Each section is stored correctly, but Android cannot use the records inside it.
# A damaged entry comes first and a good one of the same kind or name follows it.
write("classes-section-twice", profile(shipped, extra=((2, class_record(0, 3)),)), shipped)
write("methods-section-twice", profile(shipped, extra=((3, method_record(0, 5, 5)),)), shipped)
write("dex-listed-twice", profile(shipped, stale={"classes.dex": dex(3, 5, b"ONE")}), shipped)
write("dex-section-tail", profile(shipped, tail=b"\0"), shipped)
write("text-classes", profile(shipped, classes=b"classes"), shipped)
write("text-methods", profile(shipped, methods=b"methods"), shipped)
write("class-dex-unknown", profile(shipped, classes=CLASSES + class_record(2, 0)), shipped)
write("class-out-of-range", profile(shipped, classes=class_record(0, 1, 2)), shipped)
write("class-twice", profile(shipped, classes=class_record(0, 1, 0)), shipped)
# Each record counts from 0 again, so a split record names other classes or methods than the whole one.
write("class-record-split", profile(shipped, classes=class_record(0, 0) + class_record(0, 2) + class_record(1, 1)),
    shipped)
write("method-record-split", profile(shipped,
    methods=method_record(0, 5, 1) + method_record(0, 5, 3) + method_record(1, 4, 3)), shipped)
write("no-class-listed", profile(shipped, classes=class_record(0)), shipped)
write("method-dex-unknown", profile(shipped, methods=METHODS + method_record(2, 4, 0)), shipped)
write("method-out-of-range", profile(shipped, methods=method_record(0, 5, 1, 4)), shipped)
write("method-twice", profile(shipped, methods=method_record(0, 5, 1, 0)), shipped)
write("boot-method-flags", profile(shipped, methods=method_record(0, 5, 1, flags=15)), shipped)
write("hot-flag-missing", profile(shipped, methods=method_record(0, 5, 1, flags=6)), shipped)
write("method-record-short", profile(shipped, methods=METHODS[:-2]), shipped)
plain = profile(shipped, compressed=False)
write("damaged-plain-methods", plain[:-4] + b"\xff" * 4, shipped)
write("method-inline-cache", profile(shipped, methods=method_record(0, 5, 1, cache=1)), shipped)
write("no-hot-method", profile(shipped, methods=method_record(0, 5)), shipped)
# classes.dex is still named, but only classes2.dex has records.
write("no-startup-classes", profile(shipped, classes=class_record(1, 1)), shipped)
write("no-startup-methods", profile(shipped, methods=method_record(1, 4, 3)), shipped)
# A byte follows the last compressed section, inside the size that the table gives for it.
write("compressed-tail", good[:52] + struct.pack("<I", len(good) - at_methods + 1) + good[56:] + b"\0", shipped)
write("extra-descriptors", profile(shipped, extra=((1, b"\1"),)), shipped)
# Android can use each of these, but some of the classes or methods that the build selected are missing.
write("one-class-and-method", profile(shipped, classes=class_record(0, 0), methods=method_record(0, 5, 1)), shipped)
write("fewer-classes", profile(shipped, classes=class_record(0, 0) + class_record(1, 1)), shipped)
write("fewer-library-classes", profile(shipped, classes=class_record(0, 0, 2)), shipped)
write("fewer-hot-methods", profile(shipped, methods=method_record(0, 5, 1) + method_record(1, 4, 3)), shipped)
write("no-startup-flag", profile(shipped, methods=method_record(0, 5, 1, 3, flags=5) + method_record(1, 4, 3)), shipped)
write("dex-left-out", profile({"classes.dex": shipped["classes.dex"]}, classes=class_record(0, 0, 2),
    methods=method_record(0, 5, 1, 3)), shipped)
# Both profiles agree and are complete, but the app's own launch screen or its methods are not in them.
for name, options in (
    ("library-rules-only", {"first": b"Lexample/Other;"}),
    ("app-class-without-method", {"app_method": 2}),
):
    other = {**shipped, "classes.dex": dex(3, 5, b"one", **options)}
    write(name, profile(other), other, older_profile(other))
# A build without R8 has no list, and the app works without it.
unshrunk = {**shipped, "classes.dex": dex(3, 5, b"~~D8{one")}
write("d8-without-class-list", profile(unshrunk), unshrunk, older_profile(unshrunk), listed=None)
write("older-wrong-format", good, shipped, good)
write("older-damaged", good, shipped, older_profile(shipped)[:-1] + b"\xff")
# Without startup methods, the smaller record matches as long as the older profile has no such bits either.
write("app-one-flag", profile(shipped, methods=method_record(0, 5, 1, 3, flags=5) + method_record(1, 4, 3)), shipped,
    older_profile(shipped, bits=b"\xe0\x03"))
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
expect_success "$tmp_dir/app-one-flag.apk"
expect_success "$tmp_dir/d8-without-class-list.apk"
expect_success "$tmp_dir/initializer-left-out.apk"
expect_success "$tmp_dir/parent-in-unnamed-dex.apk"
# The app skips a missing list or an unknown name without an error, so its first chat would only open slower.
expect_bad_install_profile no-class-list "Bad class list assets/screen-classes.txt: missing from the APK"
expect_bad_install_profile short-class-list "1 classes of the Baseline Profile are missing"
expect_bad_install_profile stale-class-list "1 classes are not in the Baseline Profile, first: example.Removed"
expect_bad_install_profile class-list-twice "Bad class list assets/screen-classes.txt: a class is listed twice"
expect_bad_install_profile class-list-other-separator "2 classes of the Baseline Profile are missing"
expect_bad_install_profile class-list-cut-off "the last line has no newline"
expect_bad_install_profile initializer-listed "example.Library could run code on the background thread"
expect_bad_install_profile inherited-initializer-listed "MainActivity could run code on the background thread"
expect_bad_install_profile initializer-in-unnamed-dex "MainActivity could run code on the background thread"
# Android skips each of these without an error, so the app would install uncompiled.
expect_bad_install_profile no-install-profile "missing from the APK"
expect_bad_install_profile old-format "wrong profile format"
expect_bad_install_profile truncated-table "requires a buffer"
expect_bad_install_profile truncated-methods "section 3 is cut off"
expect_bad_install_profile no-methods "the profile lists no methods"
expect_bad_install_profile wrong-method-size "bytes, expected 99"
expect_bad_install_profile damaged-methods "incorrect data check"
expect_bad_install_profile stale-dex "compiled for a different classes2.dex"
expect_bad_install_profile missing-dex "names classes2.dex, which is not in the APK"
expect_bad_install_profile no-main-dex "does not cover classes.dex"
expect_bad_install_profile dex-section-second "section 0 has type 2"
expect_bad_install_profile dex-section-twice "section 1 has type 0"
expect_bad_install_profile text-classes "requires a buffer"
expect_bad_install_profile text-methods "requires a buffer"
expect_bad_install_profile class-dex-unknown "a class record names DEX file 2 of 2"
expect_bad_install_profile class-out-of-range "class 3 is not in its DEX file"
expect_bad_install_profile classes-section-twice "section 2 is there twice"
expect_bad_install_profile methods-section-twice "section 3 is there twice"
expect_bad_install_profile dex-listed-twice "classes.dex is listed twice"
expect_bad_install_profile dex-section-tail "unexpected data at its end"
expect_bad_install_profile class-twice "a class is listed twice"
expect_bad_install_profile class-record-split "DEX file 0 has two class records"
expect_bad_install_profile method-record-split "DEX file 0 has two method records"
expect_bad_install_profile no-class-listed "lists no classes of classes.dex"
expect_bad_install_profile method-dex-unknown "a method record names DEX file 2 of 2"
expect_bad_install_profile method-out-of-range "method 5 is not in its DEX file"
expect_bad_install_profile method-twice "a method is listed twice"
expect_bad_install_profile boot-method-flags "has flags 0xf, which apps cannot use"
expect_bad_install_profile hot-flag-missing "hot methods without the hot flag"
expect_bad_install_profile method-record-short "has a wrong size"
expect_bad_install_profile damaged-plain-methods "unexpected inline caches"
expect_bad_install_profile method-inline-cache "unexpected inline caches"
expect_bad_install_profile no-hot-method "lists no hot methods of classes.dex"
expect_bad_install_profile no-startup-classes "lists no classes of classes.dex"
expect_bad_install_profile no-startup-methods "lists no hot methods of classes.dex"
expect_bad_install_profile compressed-tail "section 3 does not end with its compressed data"
expect_bad_install_profile extra-descriptors "unexpected section 1"
expect_bad_install_profile one-class-and-method "the classes or methods of classes.dex differ"
expect_bad_install_profile fewer-classes "the classes or methods of classes.dex differ"
expect_bad_install_profile fewer-library-classes "the classes or methods of classes2.dex differ"
expect_bad_install_profile fewer-hot-methods "the classes or methods of classes.dex differ"
expect_bad_install_profile no-startup-flag "the classes or methods of classes.dex differ"
expect_bad_install_profile dex-left-out "the profile lacks classes2.dex"
expect_bad_install_profile library-rules-only "it has only library rules"
expect_bad_install_profile app-class-without-method "it has only library rules"
expect_bad_install_profile older-wrong-format "assets/dexopt/baseline.prof has the wrong format"
expect_bad_install_profile older-damaged "incorrect data check"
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
