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
DEX_SECTION = 0


class ProfileError(Exception):
    pass


def profile_dexes(profile):
    """Return {name: (checksum, type count, method count)} from an Android 12+ profile."""
    if profile[: len(FORMAT)] != FORMAT:
        raise ProfileError(f"wrong profile format {profile[:len(FORMAT)]!r}, expected {FORMAT!r}")
    try:
        (sections,) = struct.unpack_from("<I", profile, len(FORMAT))
        for index in range(sections):
            kind, offset, size, inflated = struct.unpack_from("<4I", profile, 12 + 16 * index)
            if kind == DEX_SECTION:
                break
        else:
            raise ProfileError("the profile lists no DEX files")
        data = profile[offset : offset + size]
        if inflated:
            data = zlib.decompress(data)
        (count,) = struct.unpack_from("<H", data)
        position, dexes = 2, {}
        for _ in range(count):
            checksum, types, methods, length = struct.unpack_from("<IIIH", data, position)
            position += 14
            dexes[data[position : position + length].decode()] = (checksum, types, methods)
            position += length
        return dexes
    except (struct.error, zlib.error, UnicodeDecodeError) as error:
        raise ProfileError(f"unreadable profile: {error}") from error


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
    if len(sys.argv) != 2:
        sys.exit("usage: python3 scripts/verify_install_profile.py <apk-path>")
    try:
        count = verify(sys.argv[1])
    except (ProfileError, OSError, zipfile.BadZipFile) as error:
        sys.exit(f"Bad install-time Baseline Profile {ASSET}: {error}")
    print(f"Verified {ASSET} against {count} DEX files")


if __name__ == "__main__":
    main()
