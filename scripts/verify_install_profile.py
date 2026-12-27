#!/usr/bin/env python3
"""Check the Baseline Profile that Android reads while installing an APK.

Android ignores the asset without an error when its format or DEX checksums are wrong,
so a stale profile would only show up as slow first launches.
"""

import struct
import sys
import zipfile
import zlib

ASSET = "assets/art-profile/baseline.prof"
FORMAT = b"pro\x00015\x00"
# Section types. A profile without classes or methods gives Android nothing to compile.
DEX_FILES, CLASSES, METHODS = 0, 2, 3


class ProfileError(Exception):
    pass


def profile_sections(profile):
    """Return {type: data} for every section, or raise when the profile is cut off or damaged."""
    if profile[: len(FORMAT)] != FORMAT:
        raise ProfileError(f"wrong profile format {profile[:len(FORMAT)]!r}, expected {FORMAT!r}")
    (count,) = struct.unpack_from("<I", profile, len(FORMAT))
    sections = {}
    for index in range(count):
        kind, offset, size, inflated = struct.unpack_from("<4I", profile, 12 + 16 * index)
        data = profile[offset : offset + size]
        if len(data) != size:
            raise ProfileError(f"section {kind} is cut off")
        if inflated:
            data = zlib.decompress(data)
            if len(data) != inflated:
                raise ProfileError(f"section {kind} has {len(data)} bytes, expected {inflated}")
        sections[kind] = data
    for kind, name in ((DEX_FILES, "DEX files"), (CLASSES, "classes"), (METHODS, "methods")):
        if not sections.get(kind):
            raise ProfileError(f"the profile lists no {name}")
    return sections


def profile_dexes(profile):
    """Return {name: (checksum, type count, method count)} from an Android 12+ profile."""
    data = profile_sections(profile)[DEX_FILES]
    (count,) = struct.unpack_from("<H", data)
    position, dexes = 2, {}
    for _ in range(count):
        checksum, types, methods, length = struct.unpack_from("<IIIH", data, position)
        position += 14
        name = data[position : position + length]
        if len(name) != length:
            raise ProfileError("the list of DEX files is cut off")
        dexes[name.decode()] = (checksum, types, methods)
        position += length
    return dexes


def verify(apk_path):
    """Return the number of matching DEX files, or raise ProfileError."""
    with zipfile.ZipFile(apk_path) as apk:
        if ASSET not in apk.namelist():
            raise ProfileError("missing from the APK")
        dexes = profile_dexes(apk.read(ASSET))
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
        return len(dexes)


def main():
    """Checks the APK named on the command line and reports the result."""
    if len(sys.argv) != 2:
        sys.exit("usage: python3 scripts/verify_install_profile.py <apk-path>")
    try:
        count = verify(sys.argv[1])
    except (ProfileError, OSError, UnicodeDecodeError, struct.error, zipfile.BadZipFile, zlib.error) as error:
        sys.exit(f"Bad install-time Baseline Profile {ASSET}: {error}")
    print(f"Verified {ASSET} against {count} DEX files")


if __name__ == "__main__":
    main()
