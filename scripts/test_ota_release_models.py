#!/usr/bin/env python3
"""Small synthetic regression fixtures; no real APK, model or signing key required."""
import hashlib
import io
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import warnings
import zipfile

import ota_release_metadata as contract


class OtaModelVerificationTest(unittest.TestCase):
    model = {"model.ncnn.param": b"synthetic-param", "model.ncnn.bin": b"synthetic-bin"}

    def setUp(self):
        lock = {name: hashlib.sha256(data).hexdigest() for name, data in self.model.items()}
        patcher = patch.object(contract, "MODEL_SHA256", lock)
        patcher.start()
        self.addCleanup(patcher.stop)

    def archive(self, items):
        stream = io.BytesIO()
        with warnings.catch_warnings():
            warnings.simplefilter("ignore", UserWarning)
            with zipfile.ZipFile(stream, "w") as apk:
                for name, data in items:
                    apk.writestr(f"assets/models/{name}", data)
        stream.seek(0)
        return stream

    def test_directory_requires_exact_pair(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for name, data in self.model.items():
                (root / name).write_bytes(data)
            contract.verify_model_directory(root)
            (root / "model.ncnn.bin").write_bytes(b"smoke model")
            with self.assertRaisesRegex(AssertionError, "hash mismatch"):
                contract.verify_model_directory(root)
            (root / "model.ncnn.bin").unlink()
            with self.assertRaisesRegex(AssertionError, "Missing"):
                contract.verify_model_directory(root)

    def test_apk_exact_pair(self):
        contract.verify_model_apk(self.archive(list(self.model.items())))

    def test_apk_missing(self):
        with self.assertRaisesRegex(AssertionError, "exactly one"):
            contract.verify_model_apk(self.archive(list(self.model.items())[:1]))

    def test_apk_substituted(self):
        with self.assertRaisesRegex(AssertionError, "hash mismatch"):
            contract.verify_model_apk(self.archive([("model.ncnn.param", b"wrong"), ("model.ncnn.bin", self.model["model.ncnn.bin"])]))

    def test_apk_duplicate(self):
        with self.assertRaisesRegex(AssertionError, "exactly one"):
            contract.verify_model_apk(self.archive(list(self.model.items()) + [("model.ncnn.bin", self.model["model.ncnn.bin"])]))

    def test_apk_empty(self):
        with self.assertRaisesRegex(AssertionError, "Invalid"):
            contract.verify_model_apk(self.archive([("model.ncnn.param", b""), ("model.ncnn.bin", self.model["model.ncnn.bin"])]))


if __name__ == "__main__":
    unittest.main()
