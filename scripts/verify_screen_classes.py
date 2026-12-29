#!/usr/bin/env python3
"""Check the list of classes that the app prepares in the background after it opens.

The app ignores a name that it cannot load, so a stale list would only show up as a slow first
chat. The list must name every class of the Baseline Profile in the same APK, except those whose
preparation could run code on the background thread: a class that has or inherits a static
initializer, or that inherits from a class of Android.
"""

import re
import struct
import sys
import zipfile
import zlib
from itertools import accumulate

from verify_install_profile import ASSET as PROFILE
from verify_install_profile import CLASSES, DEX_FILES, ProfileError, profile_dexes, profile_sections, read_classes

ASSET = "assets/screen-classes.txt"
# R8 writes this into the DEX files of a shipping build. Other builds have no list.
R8_MARKER = b"~~R8{"


class Dex:
    """The class names, parents and static initializers of one DEX file."""

    def __init__(self, data):
        self.data = data

    def u4(self, position):
        """Return the 32-bit number at this position."""
        return struct.unpack_from("<I", self.data, position)[0]

    def string(self, index):
        """Return a string of the DEX file."""
        start = self.u4(self.u4(0x3C) + 4 * index)
        # The length in front of the text takes one byte for each 7 bits.
        while self.data[start] & 0x80:
            start += 1
        return self.data[start + 1 : self.data.index(b"\0", start + 1)].decode(errors="replace")

    def type(self, index):
        """Return the name of a type as Class.forName expects it."""
        return self.string(self.u4(self.u4(0x44) + 4 * index))[1:-1].replace("/", ".")

    def parents(self):
        """Return {class: [superclass and interfaces]} for every class in the file."""
        found = {}
        for index in range(self.u4(0x60)):
            name, _, superclass, interfaces = struct.unpack_from("<4I", self.data, self.u4(0x64) + 32 * index)
            types = [] if superclass == 0xFFFFFFFF else [superclass]
            if interfaces:
                types += struct.unpack_from(f"<{self.u4(interfaces)}H", self.data, interfaces + 4)
            found[self.type(name)] = [self.type(item) for item in types]
        return found

    def initializers(self):
        """Return the classes with a static initializer. Only a class that has one can name its method."""
        methods = struct.iter_unpack("<2HI", self.data[self.u4(0x5C) :][: 8 * self.u4(0x58)])
        return {self.type(owner) for owner, _, name in methods if self.string(name) == "<clinit>"}


def preparable_classes(apk):
    """Return (profile classes that run no app or library code when prepared, all classes that may run it)."""
    sections = profile_sections(apk.read(PROFILE))
    # A parent can be in a DEX file without any profiled code, so the profile's files alone are not enough.
    dexes = {name: Dex(apk.read(name)) for name in apk.namelist() if re.fullmatch(r"classes\d*\.dex", name)}
    records = profile_dexes(sections[DEX_FILES])
    steps = read_classes(sections[CLASSES], list(records.values()))
    profiled = {dexes[name].type(index) for name, found in zip(records, steps) for index in accumulate(found)}
    parents = {name: types for dex in dexes.values() for name, types in dex.parents().items()}
    initializers = set().union(*(dex.initializers() for dex in dexes.values()))

    def runs_code(name):
        if name not in parents:
            return not name.startswith("java.")
        return name in initializers or any(map(runs_code, parents[name]))

    unsafe = set(filter(runs_code, parents))
    return profiled & parents.keys() - unsafe, unsafe


def verify(apk_path):
    """Return the number of listed classes, or None for a build without R8. Raise ProfileError for a wrong list."""
    with zipfile.ZipFile(apk_path) as apk:
        if ASSET not in apk.namelist():
            if R8_MARKER in apk.read("classes.dex"):
                raise ProfileError("missing from the APK")
            return None
        # The build ends each name with "\n". splitlines() would also split where Android does not, such as at U+2028.
        *listed, rest = apk.read(ASSET).decode().split("\n")
        expected, unsafe = preparable_classes(apk)
    if rest:
        raise ProfileError("the last line has no newline")
    if len(set(listed)) != len(listed):
        raise ProfileError("a class is listed twice")
    missing, unknown = expected - set(listed), set(listed) - expected
    if unknown & unsafe:
        raise ProfileError(f"{min(unknown & unsafe)} could run code on the background thread")
    if missing:
        raise ProfileError(f"{len(missing)} classes of the Baseline Profile are missing, first: {min(missing)}")
    if unknown:
        raise ProfileError(f"{len(unknown)} classes are not in the Baseline Profile, first: {min(unknown)}")
    return len(listed)


def main():
    """Checks the APK named on the command line and reports the result."""
    if len(sys.argv) != 2:
        sys.exit("usage: python3 scripts/verify_screen_classes.py <apk-path>")
    try:
        count = verify(sys.argv[1])
    except (ProfileError, OSError, ValueError, IndexError, KeyError, struct.error, zipfile.BadZipFile, zlib.error) as error:
        sys.exit(f"Bad class list {ASSET}: {error}")
    print(f"No {ASSET}, because R8 did not build this APK" if count is None else f"Verified {count} classes in {ASSET}")


if __name__ == "__main__":
    main()
