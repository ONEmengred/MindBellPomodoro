#!/usr/bin/env python3
"""Fail closed for official Android signing; never print signing credentials."""

from __future__ import annotations

import argparse
import base64
import binascii
import hashlib
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile

OFFICIAL_CERT_SHA256 = "5c042f782bb5fdb8e41fd56c1234de7a0b4b6e165cb56994ee503e9c87073197"
REPOSITORY = "ONEmengred/MindBellPomodoro"
MAIN_REF = "refs/heads/main"
STABLE_TAG = re.compile(r"refs/tags/v(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)")
SECRET_NAMES = (
    "KEYSTORE_BASE64",
    "KEYSTORE_STORE_PASSWORD",
    "KEYSTORE_KEY_ALIAS",
    "KEYSTORE_KEY_PASSWORD",
)


class SigningError(Exception):
    """A safe error message that does not contain credentials."""


def parse_bool(value: str) -> bool:
    if value in ("", "false"):
        return False
    if value == "true":
        return True
    raise SigningError("require_release_signing must be true or false")


def is_stable_tag(ref: str) -> bool:
    return STABLE_TAG.fullmatch(ref) is not None


def signing_policy(event: str, ref: str, manual_required: str) -> tuple[bool, bool]:
    required = is_stable_tag(ref) or parse_bool(manual_required)
    trusted = event in ("push", "workflow_dispatch") and (
        ref == MAIN_REF or is_stable_tag(ref)
    )
    if required and not trusted:
        raise SigningError("Required signing is only allowed on main or a stable version tag")
    return trusted, required


def run_checked(command: list[str], message: str) -> bytes:
    try:
        result = subprocess.run(command, stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=False)
    except OSError:
        raise SigningError(message) from None
    if result.returncode != 0:
        raise SigningError(message)
    return result.stdout


def check_trusted_checkout() -> None:
    if os.environ.get("GITHUB_REPOSITORY") != REPOSITORY:
        raise SigningError("Signing is restricted to the official repository")
    expected = os.environ.get("GITHUB_SHA", "")
    if re.fullmatch(r"[0-9a-f]{40}", expected) is None:
        raise SigningError("Expected checkout commit is missing or invalid")
    actual = run_checked(["git", "rev-parse", "HEAD"], "Cannot verify checkout commit").decode().strip()
    if actual != expected:
        raise SigningError("Checkout does not match the event commit")
    run_checked(
        ["git", "merge-base", "--is-ancestor", "HEAD", "refs/remotes/origin/main"],
        "Signing commit must be contained in origin/main",
    )


def emit_outputs(**values: str) -> None:
    output = os.environ.get("GITHUB_OUTPUT")
    if not output:
        raise SigningError("GITHUB_OUTPUT is required")
    if any("\n" in value or "\r" in value for value in values.values()):
        raise SigningError("Invalid multiline output")
    with Path(output).open("a", encoding="utf-8", newline="\n") as handle:
        for name, value in values.items():
            handle.write(f"{name}={value}\n")


def strict_base64(value: str) -> bytes:
    if not value or re.fullmatch(r"[A-Za-z0-9+/]+={0,2}", value) is None:
        raise SigningError("KEYSTORE_BASE64 must be canonical base64 without whitespace")
    try:
        decoded = base64.b64decode(value, validate=True)
    except (ValueError, binascii.Error):
        raise SigningError("KEYSTORE_BASE64 is invalid") from None
    if not decoded or base64.b64encode(decoded).decode("ascii") != value:
        raise SigningError("KEYSTORE_BASE64 is empty or noncanonical")
    return decoded


def escape_property(value: str) -> str:
    """Escape Java Properties.load(InputStream), including UTF-16 surrogate pairs."""
    result = []
    units = value.encode("utf-16-be")
    escapes = {9: "\\t", 10: "\\n", 12: "\\f", 13: "\\r"}
    for offset in range(0, len(units), 2):
        unit = int.from_bytes(units[offset:offset + 2], "big")
        char = chr(unit)
        if unit in escapes:
            result.append(escapes[unit])
        elif char in "\\ =:#!":
            result.append("\\" + char)
        elif unit < 32 or unit > 126:
            result.append(f"\\u{unit:04x}")
        else:
            result.append(char)
    return "".join(result)


def private_write(path: Path, data: bytes) -> None:
    # Exclusive creation prevents replacing pre-existing local signing material.
    with path.open("xb") as handle:
        os.chmod(path, 0o600)
        handle.write(data)


def verify_keystore(keystore: Path, keytool: str) -> None:
    common = [
        keytool, "-J-Duser.language=en", "-J-Duser.country=US",
        "-keystore", str(keystore),
        "-storepass:env", "KEYSTORE_STORE_PASSWORD",
        "-alias", os.environ["KEYSTORE_KEY_ALIAS"],
    ]
    listing = run_checked(
        common + ["-list", "-v"],
        "Keystore cannot be opened with the configured alias and store password",
    ).decode("utf-8", errors="replace")
    if "PrivateKeyEntry" not in listing:
        raise SigningError("Configured alias does not contain a private key")
    certificate = run_checked(common + ["-exportcert"], "Cannot export the alias certificate")
    if hashlib.sha256(certificate).hexdigest() != OFFICIAL_CERT_SHA256:
        raise SigningError("Keystore certificate does not match official 1.0.0/1.0.3")


def prepare_signing(required: bool, keytool: str) -> bool:
    # Recheck trust in the step that actually receives secrets.
    trusted, required = signing_policy(
        os.environ.get("GITHUB_EVENT_NAME", ""),
        os.environ.get("GITHUB_REF", ""),
        "true" if required else "false",
    )
    if not trusted:
        raise SigningError("Signing secrets cannot be restored on this event/ref")
    check_trusted_checkout()
    present = [name for name in SECRET_NAMES if os.environ.get(name, "").strip()]
    if not present:
        if required:
            raise SigningError("Required release signing secrets are absent")
        emit_outputs(enabled="false")
        print("No signing secrets configured; release output will be explicitly unsigned")
        return False
    if len(present) != len(SECRET_NAMES):
        missing = ", ".join(name for name in SECRET_NAMES if name not in present)
        raise SigningError(f"Signing secrets are incomplete; missing: {missing}")
    data = strict_base64(os.environ["KEYSTORE_BASE64"])
    workspace = Path(os.environ["GITHUB_WORKSPACE"]).resolve(strict=True)
    runner_temp = Path(os.environ["RUNNER_TEMP"]).resolve(strict=True)
    properties = workspace / "keystore.properties"
    if properties.exists() or properties.is_symlink():
        raise SigningError("Refusing to overwrite existing keystore.properties")
    directory = Path(tempfile.mkdtemp(prefix="mindbell-signing-", dir=runner_temp))
    keystore = directory / "release.p12"
    properties_created = False
    try:
        os.chmod(directory, 0o700)
        private_write(keystore, data)
        verify_keystore(keystore, keytool)
        values = {
            "storeFile": keystore.as_posix(),
            "storePassword": os.environ["KEYSTORE_STORE_PASSWORD"],
            "keyAlias": os.environ["KEYSTORE_KEY_ALIAS"],
            "keyPassword": os.environ["KEYSTORE_KEY_PASSWORD"],
        }
        # Create first, so even a write/chmod failure can be cleaned safely.
        with properties.open("xb") as handle:
            properties_created = True
            os.chmod(properties, 0o600)
            handle.write("".join(f"{key}={escape_property(value)}\n" for key, value in values.items()).encode("ascii"))
        emit_outputs(enabled="true", directory=str(directory))
    except BaseException:
        if properties_created:
            properties.unlink(missing_ok=True)
        keystore.unlink(missing_ok=True)
        directory.rmdir()
        raise
    print("Original signing certificate verified; temporary signing config prepared")
    return True


def check_apk_output(output: str) -> None:
    counts = re.findall(r"^Number of signers: ([0-9]+)\s*$", output, re.MULTILINE)
    certificates = re.findall(
        r"^Signer #([0-9]+) certificate SHA-256 digest: ([0-9a-fA-F]{64})\s*$",
        output, re.MULTILINE,
    )
    if counts != ["1"] or len(certificates) != 1 or certificates[0][0] != "1":
        raise SigningError("Release APK must contain exactly one signer")
    if certificates[0][1].lower() != OFFICIAL_CERT_SHA256:
        raise SigningError("Release APK certificate differs from official 1.0.0/1.0.3")
    if re.search(r"^Verified using v2 scheme .*: true\s*$", output, re.MULTILINE) is None:
        raise SigningError("Release APK must verify with APK Signature Scheme v2")


def verify_apk(apk: Path, apksigner: str) -> None:
    if not apk.is_file() or apk.is_symlink():
        raise SigningError("Expected signed release APK is missing or not a regular file")
    output = run_checked(
        [apksigner, "verify", "--verbose", "--print-certs", "--min-sdk-version", "26", str(apk)],
        "Release APK signature verification failed",
    ).decode("utf-8", errors="replace")
    check_apk_output(output)
    emit_outputs(verified="true")
    print(f"Release APK verified: one signer, certificate SHA-256 {OFFICIAL_CERT_SHA256}")


def cleanup_signing(directory_value: str) -> None:
    if not directory_value:
        return
    directory = Path(directory_value)
    runner_temp = Path(os.environ["RUNNER_TEMP"]).resolve(strict=True)
    if (
        directory.is_symlink()
        or directory.parent.resolve() != runner_temp
        or re.fullmatch(r"mindbell-signing-[A-Za-z0-9_-]+", directory.name) is None
    ):
        raise SigningError("Refusing cleanup outside the owned runner signing directory")
    properties = Path(os.environ["GITHUB_WORKSPACE"]).resolve(strict=True) / "keystore.properties"
    keystore = directory / "release.p12"
    expected = f"storeFile={escape_property(keystore.as_posix())}\n".encode("ascii")
    if properties.is_symlink():
        raise SigningError("Refusing to clean a symlinked signing properties file")
    if properties.exists():
        if not properties.is_file() or not properties.read_bytes().startswith(expected):
            raise SigningError("Refusing to clean unrelated signing properties")
        properties.unlink()
    keystore.unlink(missing_ok=True)
    directory.rmdir()
    print("Temporary signing material removed")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("policy")
    prepare = commands.add_parser("prepare")
    prepare.add_argument("--keytool", default="keytool")
    verify = commands.add_parser("verify-apk")
    verify.add_argument("--apk", required=True, type=Path)
    verify.add_argument("--apksigner", required=True)
    commands.add_parser("cleanup")
    args = parser.parse_args()
    try:
        if args.command == "policy":
            trusted, required = signing_policy(
                os.environ.get("GITHUB_EVENT_NAME", ""),
                os.environ.get("GITHUB_REF", ""),
                os.environ.get("REQUIRE_RELEASE_SIGNING", "false"),
            )
            if trusted:
                check_trusted_checkout()
            emit_outputs(trusted=str(trusted).lower(), required=str(required).lower())
        elif args.command == "prepare":
            prepare_signing(parse_bool(os.environ.get("REQUIRE_RELEASE_SIGNING", "false")), args.keytool)
        elif args.command == "verify-apk":
            verify_apk(args.apk, args.apksigner)
        else:
            cleanup_signing(os.environ.get("SIGNING_DIRECTORY", ""))
    except SigningError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1
    except (OSError, KeyError, UnicodeError):
        print("ERROR: Signing guard could not complete its file or environment operation", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
