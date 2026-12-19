#!/usr/bin/env python3
"""Compare a direct arm64 APK with an unsigned rebuild, without a signing key."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import shutil
import struct
import subprocess
import tempfile
import zipfile

import release_bundle as bundle
from release_bundle import require, sha256
from verify_apk_signature import verify


def release_apk(tag, directory, policy):
    """Bind the published APK to the reviewed local tag, manifest and direct app policy."""
    version = bundle.parse_release_tag(tag.removeprefix("android-"))
    ref = f"refs/tags/{tag}"
    source = bundle.command("git", "rev-parse", "--verify", ref + "^{commit}").decode().strip()
    body = bundle.command("git", "for-each-ref", "--format=%(contents)", ref).decode()
    manifest = (directory / "release-manifest.json").read_bytes()
    require(bundle.TAG_MANIFEST_RE.findall(body) == [hashlib.sha256(manifest).hexdigest()], "Tag manifest digest mismatch")
    data = json.loads(manifest)
    require(data["schemaVersion"] == 2 and data["worktreeDirty"] is False
            and data["productionRuntimeConfigurationComplete"] is True
            and data["missingProductionRuntimeConfiguration"] == [], "Incomplete production manifest")
    require(data["sourceCommit"] == source and data["versionName"] == version
            and type(data["versionCode"]) is int and data["versionCode"] > 0, "Wrong release source/version")
    require(data["applicationId"] == policy["APPLICATION_ID"]
            and data["appSigningCertificateSha256"] == policy["APP_SIGNING_SHA256"], "Wrong release policy")
    signed = directory / f"whitenoise-android-{version}-arm64-v8a.apk"
    record = data["files"][signed.name]
    require(signed.stat().st_size == record["bytes"] and sha256(signed) == record["sha256"],
            "Published APK digest/size mismatch")
    return signed, data


def check_variant(aapt2, apk, data):
    """Check the actual binary manifest and packaged ABIs, independent of the filename."""
    lines = subprocess.check_output([aapt2, "dump", "badging", apk], text=True).splitlines()
    expected = (f"package: name='{data['applicationId']}' versionCode='{data['versionCode']}' "
                f"versionName='{data['versionName']}'")
    require(any(line.startswith(expected) for line in lines), "APK package/version mismatch")
    require([line for line in lines if line.startswith("native-code:")] == ["native-code: 'arm64-v8a'"],
            "Expected only arm64-v8a native code")


def check_unsigned_layout(apk, offset):
    """Allow only the signer's 4 KiB alignment, never absorb extra bytes from the rebuild."""
    with zipfile.ZipFile(apk) as archive, apk.open("rb") as stream:
        require(not any(re.fullmatch(r"META-INF/[^/]+\.(SF|RSA|DSA|EC)", name, re.I)
                        for name in archive.namelist()), "Unexpected JAR signature")
        last = max(archive.infolist(), key=lambda info: info.header_offset)
        stream.seek(last.header_offset + 26)
        name_size, extra_size = struct.unpack("<HH", stream.read(4))
        end = last.header_offset + 30 + name_size + extra_size + last.compress_size
        if last.flag_bits & 8:
            stream.seek(end)
            end += 16 if stream.read(4) == b"PK\x07\x08" else 12
        require(end == archive.start_dir, "Unexpected gap before central directory")
        require(offset in (end, end + (-end % 4096)), "Signing block offset mismatch")


def compare(apksigner, signed, unsigned, certificate):
    """Copy only the verified v2/v3 block to a private scratch file and compare all bytes."""
    import apksigcopier as copier

    verify(apksigner, signed, certificate)
    block = copier.extract_v2_sig(str(signed))
    with tempfile.TemporaryDirectory() as tmp:
        candidate = Path(tmp) / "rebuilt.apk"
        shutil.copyfile(unsigned, candidate)
        require(copier.extract_v2_sig(str(candidate), expected=False) is None, "Rebuild is already signed")
        check_unsigned_layout(candidate, block[0])
        copier.patch_v2_sig(block, str(candidate))
        with signed.open("rb") as original, candidate.open("rb") as rebuilt:
            while True:
                chunk = original.read(1024 * 1024)
                require(chunk == rebuilt.read(1024 * 1024), "Signed APK bytes differ")
                if not chunk:
                    break
        verify(apksigner, candidate, certificate)
        return sha256(candidate)


def verify_release(tag, directory, unsigned, tools):
    """Bind the final verified bytes to the tag even if an input changes during comparison."""
    policy = bundle.properties()
    signed, data = release_apk(tag, directory, policy)
    expected = data["files"][signed.name]["sha256"]
    with tempfile.TemporaryDirectory() as tmp:
        reference = Path(tmp) / signed.name
        shutil.copyfile(signed, reference)
        require(sha256(reference) == expected, "Published APK changed before comparison")
        check_variant(tools / "aapt2", reference, data)
        digest = compare(tools / "apksigner", reference, unsigned, policy["APP_SIGNING_SHA256"])
        require(digest == expected, "Final APK digest differs from tagged release")
    return data["sourceCommit"], digest


def main():
    """Use only the repository's certificate pin, never a caller-supplied fingerprint."""
    import apksigcopier

    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("tag")
    parser.add_argument("release_dir", type=Path)
    parser.add_argument("unsigned", type=Path)
    parser.add_argument("--build-tools", required=True, type=Path)
    args = parser.parse_args()
    try:
        source, digest = verify_release(args.tag, args.release_dir, args.unsigned, args.build_tools)
    except (OSError, ValueError, KeyError, TypeError, OverflowError, struct.error, zipfile.BadZipFile,
            subprocess.CalledProcessError, apksigcopier.APKSigCopierError) as error:
        parser.error(str(error))
    print(f"Exact signed APK match: {args.tag} {source} SHA-256 {digest}")


if __name__ == "__main__":
    main()
