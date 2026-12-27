#!/usr/bin/env python3
"""Deterministic tests for the manual prerelease verifier (no Android keys or APK delivery)."""
import hashlib
import json
import struct
import subprocess
from pathlib import Path
import tempfile
import unittest
from unittest.mock import Mock, patch
import zipfile

import manual_prerelease_metadata as m


class ManualPrereleaseTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.dir = Path(self.temp.name)
        self.addCleanup(self.temp.cleanup)
        self.apk = self.dir / m.APK_NAME

    def create(self, extras=()):
        with zipfile.ZipFile(self.apk, "w") as archive:
            for name, data in [
                ("AndroidManifest.xml", b"fixture"),
                ("classes.dex", b"fixture"),
                ("lib/arm64-v8a/lib_shelfpulse_native.so", b"fixture"),
                ("assets/dexopt/baseline.prof", b"fixture"),
                *extras,
            ]:
                archive.writestr(name, data)

    def test_permitted_profile_and_exact_abi(self):
        self.create()
        m.verify_archive(self.apk, unsigned=True)

    def test_forbidden_weights_and_arbitrary_assets(self):
        for name in ("assets/models/model.ncnn.bin", "assets/model.dat",
                     "a/renamed.onnx", "ASSETS/hidden", "resource/weights.bin"):
            with self.subTest(name=name):
                self.create([(name, b"fixture")])
                with self.assertRaises(ValueError):
                    m.verify_archive(self.apk)

    def test_known_model_bytes_even_with_renamed_member(self):
        self.create([("res/raw/renamed.dat", b"blocked fixture")])
        with patch.object(m, "KNOWN_MODEL_DIGESTS", {hashlib.sha256(b"blocked fixture").hexdigest()}):
            with self.assertRaisesRegex(ValueError, "Known legacy model bytes"):
                m.verify_archive(self.apk)

    def test_exact_pinned_nonmodel_root_class_only(self):
        data = b"\xca\xfe\xba\xbeclass-fixture"
        lock = {"DebugProbesKt.bin": (len(data), hashlib.sha256(data).hexdigest())}
        with patch.object(m, "PINNED_NONMODEL_BIN", lock):
            self.create([("DebugProbesKt.bin", data)])
            m.verify_archive(self.apk)
            for name, payload in (("res/DebugProbesKt.bin", data),
                                  ("DebugProbesKt.bin", data + b"x"),
                                  ("DebugProbesKt.bin", b"x" + data[1:])):
                with self.subTest(name=name, payload=payload):
                    self.create([(name, payload)])
                    with self.assertRaises(ValueError):
                        m.verify_archive(self.apk)

    def test_exact_reviewed_resources_and_table_references_only(self):
        png = b"\x89PNG\r\n\x1a\nfixture"
        xml = b"\x03\x00\x08\x00fixture"
        entries = [(name, png if name.endswith(".png") else xml)
                   for pair in m.PINNED_RESOURCE_COLLISIONS for name in sorted(pair)]
        self.create(entries)
        paths = m.verify_archive(self.apk)
        self.assertEqual(paths, {name for name, _ in entries})
        lines = ["(config) (file) " + name + " type=" + ("PNG" if name.endswith(".png") else "XML")
                 for name in sorted(paths)]
        response = type("Response", (), {"stdout": "\n".join(lines)})()
        with patch.object(m.subprocess, "run", return_value=response), patch("builtins.print"):
            m.verify_collision_resources(self.apk, "/sdk/aapt", paths)
        for malformed in (lines[:-1], lines + [lines[0]], [line.replace("type=PNG", "type=XML") for line in lines]):
            response = type("Response", (), {"stdout": "\n".join(malformed)})()
            with patch.object(m.subprocess, "run", return_value=response):
                with self.assertRaisesRegex(ValueError, "exactly one matching AAPT2 reference"):
                    m.verify_collision_resources(self.apk, "/sdk/aapt", paths)

    def test_unreviewed_collisions_and_exact_duplicates_rejected(self):
        png = b"\x89PNG\r\n\x1a\nfixture"
        xml = b"\x03\x00\x08\x00fixture"
        for entries, error in (
            ([("res/Ab.xml", xml), ("res/ab.xml", xml)], "Unreviewed casefold"),
            ([("res/QZ.xml", xml), ("res/qz.xml", xml), ("res/Qz.xml", xml)], "Unreviewed casefold"),
            ([("res/9N.9.png", png), ("res/9N.9.png", png)], "Exact duplicate"),
            ([("res/QZ.xml/", b""), ("res/QZ.xml", xml)], "directory/file conflict"),
            ([("res/9N.9.png", png), ("res/9n.9.png", b"not png")], "magic mismatch"),
        ):
            with self.subTest(entries=entries):
                self.create(entries)
                with self.assertRaisesRegex(ValueError, error):
                    m.verify_archive(self.apk)

    def test_wrong_abi_and_traversal(self):
        for name in ("lib/x86_64/a.so", "res/../outside.dat", "/outside.dat"):
            with self.subTest(name=name):
                self.create([(name, b"fixture")])
                with self.assertRaises(ValueError):
                    m.verify_archive(self.apk)

    def test_unsigned_rejects_signature_file(self):
        self.create([("META-INF/TEST.SF", b"fixture")])
        with self.assertRaisesRegex(ValueError, "Signature file"):
            m.verify_archive(self.apk, unsigned=True)

    def test_unsigned_rejects_apk_signing_block_outside_zip_members(self):
        self.create()
        original = self.apk.read_bytes()
        eocd = original.rfind(b"PK\x05\x06")
        self.assertGreaterEqual(eocd, 0)
        start = struct.unpack_from("<I", original, eocd + 16)[0]
        footer = m.APK_SIGNING_BLOCK_MAGIC
        # Insert a deliberately malformed signature-block footer and adjust
        # the central-directory offset. ZIP members remain fully readable.
        altered = bytearray(original[:start] + footer + original[start:])
        struct.pack_into("<I", altered, eocd + len(footer) + 16, start + len(footer))
        self.apk.write_bytes(altered)
        with zipfile.ZipFile(self.apk) as archive:
            self.assertIsNone(archive.testzip())
        with self.assertRaisesRegex(ValueError, "APK signing block"):
            m.verify_archive(self.apk, unsigned=True)

    def test_signed_metadata_excludes_stable_ota_channel(self):
        self.create()
        with patch.object(m, "identity", return_value=(15, "2.5.1")), \
             patch.object(m, "signer", return_value=(m.PERSISTENT_SIGNER, False)), \
             patch.object(m.subprocess, "run"), \
             patch("builtins.print"):
            out = self.dir / m.METADATA_NAME
            m.verify_signed(self.apk, "aapt", "apksigner", "zipalign", "1" * 40, out)
            value = json.loads(out.read_text())
            self.assertEqual(value["distributionMode"], m.MODE)
            self.assertEqual(value["channel"], "manual-prerelease")
            self.assertEqual(value["tag"], "v2.5.1-manual-rc1")
            self.assertEqual(value["versionCode"], 15)
            self.assertEqual(value["versionName"], "2.5.1")
            self.assertEqual(value["apkFilename"], "ShelfPulse-Manual-2.5.1-arm64-v8a.apk")
            self.assertEqual(value["apkUrl"], f"https://github.com/{m.REPO}/releases/download/v2.5.1-manual-rc1/ShelfPulse-Manual-2.5.1-arm64-v8a.apk")
            self.assertFalse(value["automaticUpdate"])
            self.assertFalse(value["modelAssetsIncluded"])
            self.assertEqual(value["sha256"], hashlib.sha256(self.apk.read_bytes()).hexdigest())
            self.assertEqual(value["sizeBytes"], self.apk.stat().st_size)
            with self.assertRaisesRegex(ValueError, "Never emit stable OTA"):
                m.verify_signed(self.apk, "aapt", "apksigner", "zipalign", "1" * 40, self.dir / "release.json")
            with self.assertRaises(FileExistsError):
                m.verify_signed(self.apk, "aapt", "apksigner", "zipalign", "1" * 40, out)

    def test_unsigned_identity_rejects_consumed_or_mixed_profiles(self):
        for version in ((14, "2.5.0"), (14, "2.5.1"), (15, "2.5.0"), (16, "2.5.1")):
            with self.subTest(version=version), patch.object(m, "identity", return_value=version):
                with self.assertRaisesRegex(ValueError, "Unexpected manual prerelease version"):
                    m.verify_identity(self.apk, "aapt")
        with patch.object(m, "identity", return_value=(15, "2.5.1")):
            m.verify_identity(self.apk, "aapt")

    def test_wrong_signer_and_wrong_version_fail_closed(self):
        self.create()
        for version, signer in (((14, "2.5.0"), (m.PERSISTENT_SIGNER, False)),
                                ((14, "2.5.1"), (m.PERSISTENT_SIGNER, False)),
                                ((15, "2.5.0"), (m.PERSISTENT_SIGNER, False)),
                                ((16, "2.5.1"), (m.PERSISTENT_SIGNER, False)),
                                ((15, "2.5.1"), ("0" * 64, False)),
                                ((15, "2.5.1"), (m.PERSISTENT_SIGNER, True))):
            with self.subTest(version=version, signer=signer), \
                 patch.object(m, "identity", return_value=version), \
                 patch.object(m, "signer", return_value=signer), \
                 patch.object(m.subprocess, "run"):
                out = self.dir / m.METADATA_NAME
                with self.assertRaises(ValueError):
                    m.verify_signed(self.apk, "aapt", "apksigner", "zipalign", "1" * 40, out)
                self.assertFalse(out.exists())


class UnsignedApksignerVerdictTests(unittest.TestCase):
    # Standalone verdict tests exercise the real verifier entry point and
    # simulate only the external process and previously verified APK identity.
    def verify(self, result, error=None):
        apk = Mock()
        apk.stat.return_value.st_size = 123
        align = subprocess.CompletedProcess(["zipalign"], 0)
        with patch.object(m, "verify_archive", return_value=set()), \
             patch.object(m, "verify_identity"), \
             patch.object(m, "digest", return_value="fixture-sha"), \
             patch.object(m.subprocess, "run", side_effect=[align, result]) as run, \
             patch("builtins.print") as output:
            if error is None:
                m.verify_unsigned(apk, "aapt", "apksigner", "zipalign")
                output.assert_called_once_with("MANUAL_PRE_RELEASE_UNSIGNED_VERIFIED", "fixture-sha", 123)
            else:
                with self.assertRaisesRegex(ValueError, error):
                    m.verify_unsigned(apk, "aapt", "apksigner", "zipalign")
                output.assert_not_called()
            self.assertEqual(run.call_args.args[0][:4],
                             ["apksigner", "verify", "--min-sdk-version", "26"])

    def test_exact_expected_unsigned_verdict(self):
        self.verify(subprocess.CompletedProcess(
            ["apksigner"], 1, b"", b"DOES NOT VERIFY\nERROR: Missing META-INF/MANIFEST.MF\n"
        ))

    def test_successful_signed_apk_is_rejected(self):
        self.verify(subprocess.CompletedProcess(["apksigner"], 0, b"", b""),
                    "unexpectedly verifies as signed")

    def test_unexpected_nonzero_and_ambiguous_diagnostics_fail_closed(self):
        expected = b"DOES NOT VERIFY\nERROR: Missing META-INF/MANIFEST.MF\n"
        cases = [
            (1, b"", b"Error: Could not find or load main class com.android.apksigner.ApkSignerTool",
             "Could not find or load main class"),
            (-9, b"", expected, r"exit -9"),
            (137, b"", b"Killed", "Killed"),
            (2, b"", expected, r"exit 2"),
            (1, b"", b"", "exit 1"),
            (1, b"", b"DOES NOT VERIFY\nERROR: APK Signature Scheme v2 signer #1: malformed\n",
             "malformed"),
            (1, b"WARNING: unexpected\n", expected, "WARNING: unexpected"),
            (1, b"", expected + b"Exception in thread main\n", "Exception in thread"),
            (1, b"", b"x" * 4096, "truncated"),
        ]
        for status, stdout, stderr, diagnostic in cases:
            with self.subTest(status=status, stdout=stdout, stderr=stderr[:40]):
                self.verify(subprocess.CompletedProcess(["apksigner"], status, stdout, stderr), diagnostic)


if __name__ == "__main__":
    unittest.main()
