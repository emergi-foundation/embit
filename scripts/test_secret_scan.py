"""Tests for scripts/secret_scan.py. Run: python3 -m unittest scripts/test_secret_scan.py

Fake secrets are assembled at run time so this file never holds a literal one itself.
"""
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import secret_scan as ss  # noqa: E402

FAKE = "zq" + "7Rt!" + "fake" + "91"  # 10 chars, digits and a symbol


def rules(text):
    return [r for _, r in ss.scan_text(text)]


class Catches(unittest.TestCase):
    def test_value_under_password_heading(self):
        self.assertEqual(rules(f"**KEYSTORE_PASSWORD**\n```\nValue: {FAKE}\n```\n"),
                         ["literal value under a password/secret heading"])

    def test_shell_export(self):
        self.assertTrue(rules(f"export KEY_PASSWORD={FAKE}"))

    def test_properties_and_gradle(self):
        self.assertTrue(rules(f"storePassword={FAKE}"))
        self.assertTrue(rules(f'keyPassword = "{FAKE}"'))

    def test_cli_flag(self):
        self.assertTrue(rules(f"keytool -list -keystore k.jks -storepass {FAKE}"))

    def test_token_shapes(self):
        self.assertTrue(rules("ghp_" + "a1" * 18))
        self.assertTrue(rules("AKIA" + "ABCDEFGH12345678"))

    def test_real_pem_block(self):
        body = "MIIE" + "Q" * 60
        self.assertEqual(rules("-----BEGIN PRIVATE KEY-----\n" + body + "\n"), ["private key block"])

    def test_tracked_keystore_file(self):
        with tempfile.TemporaryDirectory() as d:
            p = os.path.join(d, "release.jks")
            open(p, "wb").write(b"\x00\x01")
            self.assertEqual(ss.scan_paths([p]), [f"{p}: key material file is tracked"])

    def test_output_never_contains_the_value(self):
        with tempfile.TemporaryDirectory() as d:
            p = os.path.join(d, "doc.md")
            open(p, "w").write(f"export KEYSTORE_PASSWORD={FAKE}\n")
            self.assertTrue(ss.scan_paths([p]))
            self.assertNotIn(FAKE, "\n".join(ss.scan_paths([p])))


class LeavesAlone(unittest.TestCase):
    def test_quoted_dotted_literal_is_still_a_secret(self):
        # review finding 2026-12-26: the code-reference exemption must not swallow a
        # quoted literal that happens to look like an identifier chain
        self.assertEqual(len(ss.scan_text('password = "release2026.signing"')), 1)  # secret-scan: allow
        self.assertEqual(len(ss.scan_text("storePassword='keys2026.prod'")), 1)  # secret-scan: allow
        self.assertEqual(ss.scan_text("password = config.storePassword"), [])

    def test_placeholders_and_references(self):
        for line in [
            "KEYSTORE_PASSWORD: ${{ secrets.KEYSTORE_PASSWORD }}",
            "export KEYSTORE_PASSWORD=$KEYSTORE_PASSWORD",
            'export KEY_PASSWORD="<from your password manager>"',
            "Value: <stored only in the GitHub secret of the same name>",
            "KEYSTORE_PASSWORD: android",
            'storePassword = keystoreProperties["storePassword"] as String',
            "- [ ] **Email/Password Fallback:**",
            "val apiKey = config.wattTimeApiKey?.takeIf { it.isNotBlank() }",
            "apiKey = BuildConfig.WATTTIME_API_KEY,",
            'password = props.getProperty("storePassword")',
            "Enable **Email/Password** sign-in method",
        ]:
            self.assertEqual(rules(line), [], line)

    def test_sample_pem_with_dots(self):
        self.assertEqual(rules('"private_key": "-----BEGIN PRIVATE KEY-----\\n...\\n-----END PRIVATE KEY-----\\n",'), [])

    def test_allow_marker(self):
        self.assertEqual(rules(f"password={FAKE}  # secret-scan: allow"), [])

    def test_debug_keystore_name_allowed(self):
        with tempfile.TemporaryDirectory() as d:
            p = os.path.join(d, "debug.keystore")
            open(p, "wb").write(b"\x00")
            self.assertEqual(ss.scan_paths([p]), [])


if __name__ == "__main__":
    unittest.main()
