"""Integration exercise using real SDK tools, two APKs and a disposable signer."""
from pathlib import Path
import shutil
import struct
import subprocess
import sys
import tempfile
import zipfile


def change_entry(source, output, prefix):
    """Flip a payload byte in place so the signing offset and ZIP layout stay unchanged."""
    shutil.copyfile(source, output)
    with zipfile.ZipFile(output) as archive, output.open("r+b") as stream:
        entry = next(i for i in archive.infolist() if i.filename.startswith(prefix) and i.compress_size)
        stream.seek(entry.header_offset + 26)
        position = entry.header_offset + 30 + sum(struct.unpack("<HH", stream.read(4)))
        stream.seek(position)
        value = stream.read(1)[0]
        stream.seek(position)
        stream.write(bytes([value ^ 1]))


def exercise(apksigner, first, second, tmp):
    """Sign build one locally and compare build two without supplying key material."""
    from compare_signed_apk import compare, require, sha256

    key = tmp / "fixture.p12"
    signed = tmp / "reference.apk"
    changed = tmp / "changed.apk"
    subprocess.run(["keytool", "-genkeypair", "-keystore", key, "-alias", "fixture", "-keyalg", "RSA",
                    "-storepass", "fixture", "-dname", "CN=Repro Test", "-validity", "1"], check=True)
    certificate = tmp / "fixture.der"
    subprocess.run(["keytool", "-exportcert", "-keystore", key, "-alias", "fixture",
                    "-storepass", "fixture", "-file", certificate], check=True)
    pin = sha256(certificate)
    subprocess.run([apksigner, "sign", "--ks", key, "--ks-pass", "pass:fixture",
                    "--v1-signing-enabled", "false", "--v3-signing-enabled", "false",
                    "--v4-signing-enabled", "false", "--alignment-preserved", "true",
                    "--out", signed, first], check=True)
    require(compare(apksigner, signed, second, pin) == sha256(signed), "Fixture digest mismatch")

    def reject(candidate, expected_pin, reason):
        """Ensure the expected guard rejected this case, rather than a missing tool."""
        try:
            compare(apksigner, signed, candidate, expected_pin)
        except ValueError as error:
            require(reason in str(error), f"Unexpected rejection: {error}")
        else:
            raise AssertionError(f"Missing rejection: {reason}")

    reject(second, "0" * 64, "certificate mismatch")
    reject(signed, pin, "already signed")
    for name in ("AndroidManifest.xml", "classes.dex", "resources.arsc", "lib/arm64-v8a/"):
        change_entry(second, changed, name)
        reject(changed, pin, "Signed APK bytes differ")
    shutil.copyfile(second, changed)
    with zipfile.ZipFile(changed, "a") as archive:
        archive.comment = b"extra"
    reject(changed, pin, "Signed APK bytes differ")
    print("Test-key signed APK matched exactly. Wrong signer, signed input and mutations rejected.")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as scratch:
        exercise(*map(Path, sys.argv[1:]), Path(scratch))
