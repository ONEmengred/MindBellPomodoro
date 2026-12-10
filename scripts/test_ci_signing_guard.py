#!/usr/bin/env python3
"""Exercise signing boundaries with synthetic data, without generating a key."""

from __future__ import annotations

import base64
from contextlib import redirect_stderr, redirect_stdout
import hashlib
import importlib.util
import io
import os
from pathlib import Path
import stat
import subprocess
import tempfile
import unittest
from unittest import mock

ROOT = Path(__file__).resolve().parent.parent
SPEC = importlib.util.spec_from_file_location("ci_signing_guard", ROOT / "scripts" / "ci_signing_guard.py")
assert SPEC and SPEC.loader
GUARD = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(GUARD)
SYNTHETIC_CERT = b"synthetic certificate, not a real certificate or key"
SYNTHETIC_DIGEST = hashlib.sha256(SYNTHETIC_CERT).hexdigest()


class GuardTestCase(unittest.TestCase):
    def setUp(self) -> None:
        self.temporary = tempfile.TemporaryDirectory(prefix="guard-test-", dir=ROOT.parent)
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.workspace = self.root / "workspace"
        self.runner_temp = self.root / "runner"
        self.workspace.mkdir()
        self.runner_temp.mkdir()
        self.output = self.root / "outputs"
        self.properties = self.workspace / "keystore.properties"
        patcher = mock.patch.dict(os.environ, {
            "GITHUB_REPOSITORY": GUARD.REPOSITORY,
            "GITHUB_SHA": "a" * 40,
            "GITHUB_EVENT_NAME": "push",
            "GITHUB_REF": GUARD.MAIN_REF,
            "GITHUB_WORKSPACE": str(self.workspace),
            "RUNNER_TEMP": str(self.runner_temp),
            "GITHUB_OUTPUT": str(self.output),
        }, clear=True)
        patcher.start()
        self.addCleanup(patcher.stop)

    def secrets(self) -> None:
        os.environ.update({
            "KEYSTORE_BASE64": base64.b64encode(b"synthetic bytes, not a keystore").decode(),
            "KEYSTORE_STORE_PASSWORD": "store=synthetic",
            "KEYSTORE_KEY_ALIAS": "synthetic-alias",
            "KEYSTORE_KEY_PASSWORD": "key:synthetic",
        })

    @staticmethod
    def keytool(command: list[str], message: str) -> bytes:
        if "-list" in command:
            return b"Alias name: synthetic-alias\nEntry type: PrivateKeyEntry\n"
        return SYNTHETIC_CERT

    def prepare(self, required: bool = True) -> bool:
        with mock.patch.object(GUARD, "check_trusted_checkout"), \
             mock.patch.object(GUARD, "OFFICIAL_CERT_SHA256", SYNTHETIC_DIGEST), \
             mock.patch.object(GUARD, "run_checked", side_effect=self.keytool), \
             redirect_stdout(io.StringIO()):
            return GUARD.prepare_signing(required, "keytool")

    def outputs(self) -> dict[str, str]:
        return dict(line.split("=", 1) for line in self.output.read_text().splitlines())

    def assert_no_material(self) -> None:
        self.assertFalse(self.properties.exists())
        self.assertEqual(list(self.runner_temp.iterdir()), [])

    def test_policy_event_and_ref_matrix(self) -> None:
        for event in ("push", "workflow_dispatch"):
            self.assertEqual(GUARD.signing_policy(event, GUARD.MAIN_REF, "false"), (True, False))
            self.assertEqual(GUARD.signing_policy(event, "refs/tags/v1.0.4", "false"), (True, True))
        for event, ref in (
            ("pull_request", "refs/pull/1/merge"),
            ("schedule", GUARD.MAIN_REF),
            ("push", "refs/heads/fix/example"),
            ("workflow_dispatch", "refs/heads/fix/example"),
        ):
            with self.subTest(event=event, ref=ref):
                self.assertEqual(GUARD.signing_policy(event, ref, "false"), (False, False))
                with self.assertRaises(GUARD.SigningError):
                    GUARD.signing_policy(event, ref, "true")
        self.assertEqual(GUARD.signing_policy("workflow_dispatch", GUARD.MAIN_REF, "true"), (True, True))

    def test_stable_tag_requires_exact_version(self) -> None:
        for ref in ("refs/tags/v1.0.4", "refs/tags/v10.2.0"):
            self.assertTrue(GUARD.is_stable_tag(ref))
        for ref in ("refs/tags/v01.0.4", "refs/tags/v1.0.4-rc1", "refs/tags/v1x0x4", "refs/tags/v1.0.4\n"):
            self.assertFalse(GUARD.is_stable_tag(ref))

    def test_boolean_values_are_strict(self) -> None:
        for value in ("False", "1", "yes", " true"):
            with self.subTest(value=value), self.assertRaises(GUARD.SigningError):
                GUARD.signing_policy("push", GUARD.MAIN_REF, value)

    def test_checkout_requires_official_repository(self) -> None:
        os.environ["GITHUB_REPOSITORY"] = "fork/example"
        with mock.patch.object(GUARD, "run_checked") as run, self.assertRaises(GUARD.SigningError):
            GUARD.check_trusted_checkout()
        run.assert_not_called()

    def test_checkout_requires_exact_event_commit_and_main_ancestry(self) -> None:
        with mock.patch.object(GUARD, "run_checked", return_value=b"b" * 40):
            with self.assertRaisesRegex(GUARD.SigningError, "does not match"):
                GUARD.check_trusted_checkout()
        with mock.patch.object(GUARD, "run_checked", side_effect=[b"a" * 40, GUARD.SigningError("not on main")]):
            with self.assertRaisesRegex(GUARD.SigningError, "not on main"):
                GUARD.check_trusted_checkout()
        with mock.patch.object(GUARD, "run_checked", side_effect=[b"a" * 40, b""]) as run:
            GUARD.check_trusted_checkout()
        self.assertEqual(run.call_args.args[0], ["git", "merge-base", "--is-ancestor", "HEAD", "refs/remotes/origin/main"])

    def test_base64_must_be_canonical_and_nonempty(self) -> None:
        self.assertEqual(GUARD.strict_base64("YQ=="), b"a")
        for value in ("", "YQ==\n", " YQ==", "YQ=", "YR==", "YWJj=", "not base64", "===="):
            with self.subTest(value=value), self.assertRaises(GUARD.SigningError):
                GUARD.strict_base64(value)

    def test_properties_escape_controls_paths_and_supplementary_unicode(self) -> None:
        value = " C:\\tmp\\a=b:#!\t\n\r\f" + chr(0x2603) + chr(0x1F514)
        expected = r"\ C\:\\tmp\\a\=b\:\#\!\t\n\r\f\u2603\ud83d\udd14"
        self.assertEqual(GUARD.escape_property(value), expected)

    def test_outputs_are_real_lines_and_refuse_injection(self) -> None:
        GUARD.emit_outputs(enabled="true", directory="safe")
        self.assertEqual(self.output.read_bytes(), b"enabled=true\ndirectory=safe\n")
        for value in ("unsafe\nkey=true", "unsafe\rkey=true"):
            with self.assertRaises(GUARD.SigningError):
                GUARD.emit_outputs(directory=value)

    def test_optional_absent_secrets_allow_only_unsigned(self) -> None:
        self.assertFalse(self.prepare(False))
        self.assertEqual(self.outputs(), {"enabled": "false"})
        self.assert_no_material()

    def test_required_absent_secrets_and_stable_tag_cannot_downgrade(self) -> None:
        for ref, required in ((GUARD.MAIN_REF, True), ("refs/tags/v1.0.4", False)):
            os.environ["GITHUB_REF"] = ref
            with self.subTest(ref=ref), self.assertRaisesRegex(GUARD.SigningError, "absent"):
                self.prepare(required)
            self.assert_no_material()

    def test_partial_secrets_are_rejected_even_for_optional_build(self) -> None:
        self.secrets()
        del os.environ["KEYSTORE_KEY_PASSWORD"]
        with self.assertRaisesRegex(GUARD.SigningError, "incomplete"):
            self.prepare(False)
        self.assert_no_material()

    def test_untrusted_event_cannot_restore_secrets(self) -> None:
        self.secrets()
        os.environ["GITHUB_EVENT_NAME"] = "pull_request"
        with self.assertRaises(GUARD.SigningError):
            self.prepare(False)
        self.assert_no_material()

    def test_prepare_and_cleanup_owned_material(self) -> None:
        self.secrets()
        self.assertTrue(self.prepare())
        directory = Path(self.outputs()["directory"])
        self.assertEqual((directory / "release.p12").read_bytes(), b"synthetic bytes, not a keystore")
        self.assertTrue(self.properties.read_bytes().startswith(b"storeFile="))
        if os.name == "posix":
            self.assertEqual(stat.S_IMODE(directory.stat().st_mode), 0o700)
            for path in (self.properties, directory / "release.p12"):
                self.assertEqual(stat.S_IMODE(path.stat().st_mode), 0o600)
        with redirect_stdout(io.StringIO()):
            GUARD.cleanup_signing(str(directory))
        self.assert_no_material()

    def test_preexisting_properties_are_preserved(self) -> None:
        self.secrets()
        self.properties.write_bytes(b"preserve this configuration")
        with self.assertRaisesRegex(GUARD.SigningError, "overwrite"):
            self.prepare()
        self.assertEqual(self.properties.read_bytes(), b"preserve this configuration")
        self.assertEqual(list(self.runner_temp.iterdir()), [])

    def test_public_certificate_alias_is_rejected(self) -> None:
        self.secrets()
        with mock.patch.object(GUARD, "check_trusted_checkout"), \
             mock.patch.object(GUARD, "run_checked", return_value=b"Entry type: trustedCertEntry"):
            with self.assertRaisesRegex(GUARD.SigningError, "private key"):
                GUARD.prepare_signing(True, "keytool")
        self.assert_no_material()

    def test_wrong_certificate_is_rejected_and_removed(self) -> None:
        self.secrets()
        with mock.patch.object(GUARD, "check_trusted_checkout"), \
             mock.patch.object(GUARD, "run_checked", side_effect=self.keytool):
            with self.assertRaisesRegex(GUARD.SigningError, "does not match"):
                GUARD.prepare_signing(True, "keytool")
        self.assert_no_material()

    def test_export_failure_cleans_partial_material(self) -> None:
        self.secrets()
        with mock.patch.object(GUARD, "check_trusted_checkout"), \
             mock.patch.object(GUARD, "run_checked", side_effect=[b"PrivateKeyEntry", GUARD.SigningError("export failed")]):
            with self.assertRaisesRegex(GUARD.SigningError, "export failed"):
                GUARD.prepare_signing(True, "keytool")
        self.assert_no_material()

    def test_properties_write_failure_cleans_partial_material(self) -> None:
        self.secrets()
        original = Path.open
        def open_file(path, *args, **kwargs):
            if path == self.properties:
                raise OSError("synthetic failure")
            return original(path, *args, **kwargs)
        with mock.patch.object(Path, "open", open_file):
            with self.assertRaises(OSError):
                self.prepare()
        self.assert_no_material()

    def test_child_process_error_does_not_emit_its_output(self) -> None:
        result = subprocess.CompletedProcess([], 1, b"synthetic confidential stdout", b"synthetic confidential stderr")
        with mock.patch.object(GUARD.subprocess, "run", return_value=result):
            with self.assertRaisesRegex(GUARD.SigningError, "^safe failure$"):
                GUARD.run_checked(["keytool"], "safe failure")
        with mock.patch.object(GUARD.subprocess, "run", side_effect=OSError("synthetic confidential error")):
            with self.assertRaisesRegex(GUARD.SigningError, "^safe failure$"):
                GUARD.run_checked(["keytool"], "safe failure")

    def test_cleanup_refuses_outside_or_unrelated_directory(self) -> None:
        for directory in (self.root / "mindbell-signing-test", self.runner_temp / "unrelated"):
            directory.mkdir()
            with self.assertRaisesRegex(GUARD.SigningError, "outside"):
                GUARD.cleanup_signing(str(directory))
            self.assertTrue(directory.exists())
        directory = self.runner_temp / "mindbell-signing-test"
        directory.mkdir()
        self.properties.write_bytes(b"storeFile=/unrelated\n")
        with self.assertRaisesRegex(GUARD.SigningError, "unrelated"):
            GUARD.cleanup_signing(str(directory))
        self.assertTrue(self.properties.exists())

    @staticmethod
    def apk_output() -> str:
        return (
            "Verifies\nVerified using v2 scheme (APK Signature Scheme v2): true\n"
            "Number of signers: 1\nSigner #1 certificate SHA-256 digest: "
            + SYNTHETIC_DIGEST + "\n"
        )

    def test_apk_requires_exactly_one_official_v2_signer(self) -> None:
        text = self.apk_output()
        with mock.patch.object(GUARD, "OFFICIAL_CERT_SHA256", SYNTHETIC_DIGEST):
            GUARD.check_apk_output(text)
            for bad in (
                text.replace("Number of signers: 1", "Number of signers: 2"),
                text + "Signer #2 certificate SHA-256 digest: " + SYNTHETIC_DIGEST + "\n",
                text.replace(SYNTHETIC_DIGEST, "ab" * 32),
                text.replace("): true", "): false"),
                text.replace("Number of signers: 1\n", ""),
                "",
            ):
                with self.subTest(output=bad), self.assertRaises(GUARD.SigningError):
                    GUARD.check_apk_output(bad)

    def test_verify_apk_emits_success_only_after_process_and_certificate_checks(self) -> None:
        apk = self.root / "app-release.apk"
        apk.write_bytes(b"synthetic bytes, not an APK")
        with mock.patch.object(GUARD, "run_checked", return_value=self.apk_output().encode()), \
             mock.patch.object(GUARD, "OFFICIAL_CERT_SHA256", SYNTHETIC_DIGEST), redirect_stdout(io.StringIO()):
            GUARD.verify_apk(apk, "apksigner")
        self.assertEqual(self.outputs(), {"verified": "true"})
        self.output.unlink()
        with mock.patch.object(GUARD, "run_checked", side_effect=GUARD.SigningError("unsigned APK")):
            with self.assertRaises(GUARD.SigningError):
                GUARD.verify_apk(apk, "apksigner")
        self.assertFalse(self.output.exists())
        with self.assertRaisesRegex(GUARD.SigningError, "missing"):
            GUARD.verify_apk(self.root / "absent.apk", "apksigner")

    def test_main_reports_sanitized_environment_failure(self) -> None:
        error = io.StringIO()
        with mock.patch.object(GUARD.sys, "argv", ["guard", "prepare"]), \
             mock.patch.object(GUARD, "prepare_signing", side_effect=OSError("synthetic confidential error")), \
             redirect_stderr(error):
            self.assertEqual(GUARD.main(), 1)
        self.assertNotIn("synthetic confidential", error.getvalue())


if __name__ == "__main__":
    unittest.main()
