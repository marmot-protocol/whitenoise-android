#!/usr/bin/env python3
"""Check the Baseline Profile that Android reads while installing an APK.

Android ignores the asset without an error when its format or DEX checksums are wrong,
so a stale profile would only show up as slow first launches. The APK also carries the same
profile for older Android versions, which shows whether any class or method is missing here.
"""

import struct
import sys
import zipfile
import zlib
from itertools import accumulate

ASSET = "assets/art-profile/baseline.prof"
FORMAT = b"pro\x00015\x00"
OLDER_ASSET = "assets/dexopt/baseline.prof"
OLDER_FORMAT = b"pro\x00010\x00"
# Section types. A profile without classes or methods gives Android nothing to compile.
DEX_FILES, CLASSES, METHODS = 0, 2, 3
# The method flag that makes Android compile a method, and the two flags stored as one bit per method.
HOT_METHOD = 1
BITMAP_FLAGS = (2, 4)
APP_METHOD_FLAGS = HOT_METHOD | sum(BITMAP_FLAGS)
# The app's launch screen. Only the app's own profile covers it, never the profile of a library.
APP_CLASS = b"Ldev/ipf/whitenoise/android/MainActivity;"


class ProfileError(Exception):
    pass


def decompress(data, size, what):
    """Return the size bytes that data holds, or raise when it is not exactly one complete zlib stream."""
    stream = zlib.decompressobj()
    inflated = stream.decompress(data)
    if len(inflated) != size:
        raise ProfileError(f"{what} has {len(inflated)} bytes, expected {size}")
    if not stream.eof or stream.unused_data:
        raise ProfileError(f"{what} does not end with its compressed data")
    return inflated


def profile_sections(profile):
    """Return {type: data} for every section, or raise when the profile is cut off or damaged."""
    if profile[: len(FORMAT)] != FORMAT:
        raise ProfileError(f"wrong profile format {profile[:len(FORMAT)]!r}, expected {FORMAT!r}")
    (count,) = struct.unpack_from("<I", profile, len(FORMAT))
    sections = {}
    for index in range(count):
        kind, offset, size, inflated = struct.unpack_from("<4I", profile, 12 + 16 * index)
        if (kind == DEX_FILES) != (index == 0):
            raise ProfileError(f"section {index} has type {kind}, but Android wants the DEX files first and only once")
        # Android knows two more section types, but the build does not write them.
        if kind not in (DEX_FILES, CLASSES, METHODS):
            raise ProfileError(f"unexpected section {kind}")
        if kind in sections:
            raise ProfileError(f"section {kind} is there twice")
        data = profile[offset : offset + size]
        if len(data) != size:
            raise ProfileError(f"section {kind} is cut off")
        if inflated:
            data = decompress(data, inflated, f"section {kind}")
        sections[kind] = data
    for kind, name in ((DEX_FILES, "DEX files"), (CLASSES, "classes"), (METHODS, "methods")):
        if not sections.get(kind):
            raise ProfileError(f"the profile lists no {name}")
    return sections


def profile_dexes(data):
    """Return {name: (checksum, type count, method count)} from the DEX files section."""
    (count,) = struct.unpack_from("<H", data)
    position, dexes = 2, {}
    for _ in range(count):
        checksum, types, methods, length = struct.unpack_from("<IIIH", data, position)
        position += 14
        name = data[position : position + length]
        if len(name) != length:
            raise ProfileError("the list of DEX files is cut off")
        if name.decode() in dexes:
            raise ProfileError(f"{name.decode()} is listed twice")
        dexes[name.decode()] = (checksum, types, methods)
        position += length
    if position != len(data):
        raise ProfileError("the list of DEX files has unexpected data at its end")
    return dexes


def check_indexes(diffs, limit, what):
    """Raise unless diffs, the steps between the stored indexes, always rise and stay below limit."""
    if 0 in diffs[1:]:
        raise ProfileError(f"a {what} is listed twice")
    index = sum(diffs)
    if diffs and index >= limit:
        raise ProfileError(f"{what} {index} is not in its DEX file, which has {limit}")


def check_record_dex(dex, seen, dexes, what):
    """Raise unless dex is one of dexes and has no earlier record. The build writes one record per DEX file."""
    if dex >= len(dexes):
        raise ProfileError(f"a {what} record names DEX file {dex} of {len(dexes)}")
    if dex in seen:
        raise ProfileError(f"DEX file {dex} has two {what} records")
    seen.add(dex)


def read_classes(data, dexes):
    """Read every class record as Android does; return the index steps of the classes per DEX file."""
    position, seen, classes = 0, set(), [()] * len(dexes)
    while position < len(data):
        dex, count = struct.unpack_from("<2H", data, position)
        diffs = struct.unpack_from(f"<{count}H", data, position + 4)
        position += 4 + 2 * count
        check_record_dex(dex, seen, dexes, "class")
        check_indexes(diffs, dexes[dex][1], "class")
        classes[dex] = diffs
    return classes


def read_methods(data, dexes):
    """Read every method record as Android does; return (index steps of the hot methods, bits) per DEX file."""
    position, seen, records = 0, set(), [((), 0)] * len(dexes)
    while position < len(data):
        dex, size, flags = struct.unpack_from("<HIH", data, position)
        check_record_dex(dex, seen, dexes, "method")
        if flags & ~APP_METHOD_FLAGS:
            raise ProfileError(f"the method record of DEX file {dex} has flags {flags:#x}, which apps cannot use")
        methods = dexes[dex][2]
        # One bit per method for each flag except "hot", whose methods are listed after the bitmap.
        bitmap = (bin(flags & ~HOT_METHOD).count("1") * methods + 7) // 8
        start, end = position + 8 + bitmap, position + 6 + size
        if start > end or end > len(data) or (end - start) % 4:
            raise ProfileError(f"the method record of DEX file {dex} has a wrong size")
        if start != end and not flags & HOT_METHOD:
            raise ProfileError(f"the method record of DEX file {dex} lists hot methods without the hot flag")
        pairs = struct.unpack_from(f"<{(end - start) // 2}H", data, start)
        # The build writes no inline caches, so the second number of each pair is always 0.
        if any(pairs[1::2]):
            raise ProfileError(f"the method record of DEX file {dex} has unexpected inline caches")
        check_indexes(pairs[::2], methods, "method")
        records[dex] = (pairs[::2], method_bits(data[position + 8 : start], flags, methods))
        position = end
    return records


def method_bits(bitmap, flags, methods):
    """Return the bitmap as a number that has room for both flags, as in the older format."""
    stored, bits = int.from_bytes(bitmap, "little"), 0
    for index, flag in enumerate(BITMAP_FLAGS):
        if flags & flag:
            bits |= (stored & ((1 << methods) - 1)) << (index * methods)
            stored >>= methods
    return bits


def covers_app_class(dex, classes, hot_methods):
    """Whether the profile lists APP_CLASS of this DEX file and one of its methods as hot. The arguments are steps."""
    (types,) = struct.unpack_from("<I", dex, 0x44)
    (methods,) = struct.unpack_from("<I", dex, 0x5C)
    (strings,) = struct.unpack_from("<I", dex, 0x3C)

    def is_app_class(index):
        (name,) = struct.unpack_from("<I", dex, types + 4 * index)
        (start,) = struct.unpack_from("<I", dex, strings + 4 * name)
        # The length in front of a string takes one byte as long as the string is shorter than 128 characters.
        return dex[start + 1 : start + 2 + len(APP_CLASS)] == APP_CLASS + b"\0"

    owners = (struct.unpack_from("<H", dex, methods + 8 * index)[0] for index in accumulate(hot_methods))
    return any(map(is_app_class, accumulate(classes))) and any(map(is_app_class, set(owners)))


def older_records(profile):
    """Return {DEX file name: (class steps, (hot method steps, bits))} from the profile for older Android versions."""
    if profile[: len(OLDER_FORMAT)] != OLDER_FORMAT:
        raise ProfileError(f"{OLDER_ASSET} has the wrong format {profile[:len(OLDER_FORMAT)]!r}")
    count, inflated, size = struct.unpack_from("<BII", profile, len(OLDER_FORMAT))
    data = decompress(profile[17 : 17 + size], inflated, OLDER_ASSET)
    position, headers, records = 0, [], {}
    for _ in range(count):
        length, classes, hot_size, _, methods = struct.unpack_from("<2H3I", data, position)
        position += 16 + length
        headers.append((data[position - length : position].decode(), classes, hot_size, methods))
    for name, classes, hot_size, methods in headers:
        hot = struct.unpack_from(f"<{hot_size // 2}H", data, position)[::2]
        position += hot_size
        steps = struct.unpack_from(f"<{classes}H", data, position)
        position += 2 * classes
        end = position + (len(BITMAP_FLAGS) * methods + 7) // 8
        records[name] = (steps, (hot, int.from_bytes(data[position:end], "little")))
        position = end
    if position != len(data):
        raise ProfileError(f"{OLDER_ASSET} has a wrong size")
    return records


def verify(apk_path):
    """Return the number of matching DEX files, or raise ProfileError."""
    with zipfile.ZipFile(apk_path) as apk:
        if ASSET not in apk.namelist():
            raise ProfileError("missing from the APK")
        sections = profile_sections(apk.read(ASSET))
        dexes = profile_dexes(sections[DEX_FILES])
        if "classes.dex" not in dexes:
            raise ProfileError("the profile does not cover classes.dex")
        for name, expected in dexes.items():
            if name not in apk.namelist():
                raise ProfileError(f"the profile names {name}, which is not in the APK")
            dex = apk.read(name)
            actual = (
                zlib.crc32(dex),
                struct.unpack_from("<I", dex, 0x40)[0],
                struct.unpack_from("<I", dex, 0x58)[0],
            )
            if actual != expected:
                raise ProfileError(f"the profile was compiled for a different {name}")
        records = list(dexes.values())
        # The release build puts the code that runs at startup in classes.dex, so that file needs records of its own.
        startup = list(dexes).index("classes.dex")
        classes = read_classes(sections[CLASSES], records)
        if not classes[startup]:
            raise ProfileError("the profile lists no classes of classes.dex")
        methods = read_methods(sections[METHODS], records)
        if not methods[startup][0]:
            raise ProfileError("the profile lists no hot methods of classes.dex")
        # The build writes both files from the same rules, so a difference means that one of them is incomplete.
        older = older_records(apk.read(OLDER_ASSET))
        for name, *found in zip(dexes, classes, methods):
            if older.pop(name, None) != tuple(found):
                raise ProfileError(f"the classes or methods of {name} differ from {OLDER_ASSET}")
        if older:
            raise ProfileError(f"the profile lacks {', '.join(older)}, which {OLDER_ASSET} covers")
        # Two profiles that agree can still both lack the app's own rules and hold only those of its libraries.
        if not any(covers_app_class(apk.read(name), *found) for name, *found in zip(dexes, classes, (hot for hot, _ in methods))):
            raise ProfileError("the profile lacks the app's launch screen, so it has only library rules")
        return len(dexes)


def main():
    """Checks the APK named on the command line and reports the result."""
    if len(sys.argv) != 2:
        sys.exit("usage: python3 scripts/verify_install_profile.py <apk-path>")
    try:
        count = verify(sys.argv[1])
    except (ProfileError, OSError, UnicodeDecodeError, KeyError, struct.error, zipfile.BadZipFile, zlib.error) as error:
        sys.exit(f"Bad install-time Baseline Profile {ASSET}: {error}")
    print(f"Verified {ASSET} against {count} DEX files")


if __name__ == "__main__":
    main()
