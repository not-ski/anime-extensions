import importlib.util
import unittest
from pathlib import Path
from unittest.mock import patch

script = Path(__file__).with_name("publish-sextb-repo.py")
spec = importlib.util.spec_from_file_location("publish_sextb_repo", script)
publisher = importlib.util.module_from_spec(spec)
spec.loader.exec_module(publisher)

FINGERPRINT = "a" * 64


class SigningFingerprintTest(unittest.TestCase):
    def fingerprint_from_output(self, output: str) -> str:
        with (
            patch.object(publisher, "get_build_tool", return_value=Path("apksigner")),
            patch.object(publisher.subprocess, "check_output", return_value=output),
        ):
            return publisher.signing_fingerprint(Path("test.apk"))

    def test_standard_signer(self):
        self.assertEqual(
            FINGERPRINT,
            self.fingerprint_from_output(f"Signer #1 certificate SHA-256 digest: {FINGERPRINT}\n"),
        )

    def test_build_tools_37_v2_signer(self):
        self.assertEqual(
            FINGERPRINT,
            self.fingerprint_from_output(f"V2 Signer: certificate SHA-256 digest: {FINGERPRINT}\n"),
        )

    def test_build_tools_37_rejects_multiple_v2_signers(self):
        with self.assertRaisesRegex(RuntimeError, "Expected one verified APK signing key"):
            self.fingerprint_from_output(
                f"V2 Signer: certificate SHA-256 digest: {FINGERPRINT}\n"
                f"V2 Signer: certificate SHA-256 digest: {FINGERPRINT}\n",
            )

    def test_sdk_range_signers_with_same_key(self):
        self.assertEqual(
            FINGERPRINT,
            self.fingerprint_from_output(
                f"Signer (minSdkVersion=33, maxSdkVersion=2147483647) certificate SHA-256 digest: {FINGERPRINT}\n"
                f"Signer (minSdkVersion=28, maxSdkVersion=32) certificate SHA-256 digest: {FINGERPRINT}\n",
            ),
        )

    def test_rejects_different_keys(self):
        with self.assertRaisesRegex(RuntimeError, "Expected one verified APK signing key"):
            self.fingerprint_from_output(
                f"Signer (minSdkVersion=33, maxSdkVersion=2147483647) certificate SHA-256 digest: {FINGERPRINT}\n"
                f"Signer (minSdkVersion=28, maxSdkVersion=32) certificate SHA-256 digest: {'b' * 64}\n",
            )

    def test_rejects_unrecognized_certificate_label(self):
        with self.assertRaisesRegex(RuntimeError, "Signer \\(unknown\\)"):
            self.fingerprint_from_output(f"Signer (unknown) certificate SHA-256 digest: {FINGERPRINT}\n")


if __name__ == "__main__":
    unittest.main()
