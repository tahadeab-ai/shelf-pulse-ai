#!/usr/bin/env python3
"""Deterministic tests for the manual prerelease verifier (no Android keys or APK delivery)."""
import hashlib
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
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

    def test_signed_metadata_excludes_stable_ota_channel(self):
        self.create()
        with patch.object(m, "identity", return_value=(14, "2.5.0")), \
             patch.object(m, "signer", return_value=(m.PERSISTENT_SIGNER, False)), \
             patch.object(m.subprocess, "run"), \
             patch("builtins.print"):
            out = self.dir / m.METADATA_NAME
            m.verify_signed(self.apk, "aapt", "apksigner", "zipalign", "1" * 40, out)
            value = json.loads(out.read_text())
            self.assertEqual(value["distributionMode"], m.MODE)
            self.assertEqual(value["channel"], "manual-prerelease")
            self.assertEqual(value["tag"], m.TAG)
            self.assertFalse(value["automaticUpdate"])
            self.assertFalse(value["modelAssetsIncluded"])
            self.assertEqual(value["sha256"], hashlib.sha256(self.apk.read_bytes()).hexdigest())
            self.assertEqual(value["sizeBytes"], self.apk.stat().st_size)
            with self.assertRaisesRegex(ValueError, "Never emit stable OTA"):
                m.verify_signed(self.apk, "aapt", "apksigner", "zipalign", "1" * 40, self.dir / "release.json")
            with self.assertRaises(FileExistsError):
                m.verify_signed(self.apk, "aapt", "apksigner", "zipalign", "1" * 40, out)

    def test_wrong_signer_and_wrong_version_fail_closed(self):
        self.create()
        for version, signer in (((15, "2.5.0"), (m.PERSISTENT_SIGNER, False)),
                                ((14, "2.5.0"), ("0" * 64, False)),
                                ((14, "2.5.0"), (m.PERSISTENT_SIGNER, True))):
            with self.subTest(version=version, signer=signer), \
                 patch.object(m, "identity", return_value=version), \
                 patch.object(m, "signer", return_value=signer), \
                 patch.object(m.subprocess, "run"):
                out = self.dir / m.METADATA_NAME
                with self.assertRaises(ValueError):
                    m.verify_signed(self.apk, "aapt", "apksigner", "zipalign", "1" * 40, out)
                self.assertFalse(out.exists())


if __name__ == "__main__":
    unittest.main()
