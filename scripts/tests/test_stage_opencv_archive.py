"""Synthetic-only qualification for the fixed v34 OpenCV archive candidate."""
import hashlib
import io
import os
from pathlib import Path
import resource
import subprocess
import tempfile
import unittest
from unittest.mock import patch
import zipfile

from scripts import stage_opencv_archive as opencv


def sha(data):
    return hashlib.sha256(data).hexdigest()


def valid_members():
    jni = "sdk/native/jni/"
    items = {
        jni + "OpenCVConfig.cmake": b"# fixed synthetic root config\n",
        jni + "include/opencv2/core.hpp": b"synthetic core header",
        jni + "include/opencv2/imgproc.hpp": b"synthetic imgproc header",
        jni + "include/opencv2/core/version.hpp": (
            b"#define CV_VERSION_MAJOR    4\n#define CV_VERSION_MINOR    12\n"
            b"#define CV_VERSION_REVISION 0\n"
        ),
    }
    for abi in opencv.ABIS:
        items[jni + "abi-" + abi + "/OpenCVConfig.cmake"] = (
            b'set(OpenCV_ANDROID_NATIVE_API_LEVEL "21")\n'
        )
        for name in ("libopencv_core.a", "libopencv_imgproc.a"):
            items["sdk/native/staticlibs/" + abi + "/" + name] = b"!<arch>\nfixture only"
    return items


def make_zip(changes=None):
    members = valid_members()
    for name, value in (changes or {}).items():
        if value is None:
            del members[name]
        else:
            members[name] = value
    stream = io.BytesIO()
    with zipfile.ZipFile(stream, "w", zipfile.ZIP_DEFLATED) as archive:
        for name, data in members.items():
            archive.writestr(opencv.OPENCV_PREFIX + "/" + name, data)
    return stream.getvalue()


class OpenCvFreshTest(unittest.TestCase):
    def setUp(self):
        self.previous_umask = os.umask(0o077)
        self.addCleanup(os.umask, self.previous_umask)

    def project(self, root, *, target=True):
        cpp = root / "app/src/main/cpp"
        cpp.mkdir(parents=True)
        (cpp / "CMakeLists.txt").write_bytes(b"synthetic anchor")
        dest = cpp / "third_party"
        if target:
            dest.mkdir()
        return cpp, dest

    def fixture(self, root, data, *, pin_size=None, pin_hash=None, race=None):
        def download(stream):
            stream.write(data)
            stream.flush()
            if race is not None:
                race.mkdir()
                (race / "keep").write_bytes(b"old")
        with patch.object(opencv, "OPENCV_SIZE", len(data) if pin_size is None else pin_size), patch.object(
                opencv, "OPENCV_SHA256", sha(data) if pin_hash is None else pin_hash), patch.object(
                opencv, "download_fixed", side_effect=download) as mocked:
            try:
                opencv.install_project_fresh(root)
            finally:
                mocked.assert_called_once()

    def denied_layout(self, changes):
        data = make_zip(changes)
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp).resolve()
            _, target = self.project(root)
            with self.assertRaises((ValueError, OSError, zipfile.BadZipFile)):
                self.fixture(root, data)
            self.assertFalse((target / opencv.FINAL_NAME).exists())
            stage = target / opencv.STAGE_NAME
            self.assertTrue(stage.is_dir())
            self.assertEqual((stage / opencv.ARCHIVE_NAME).read_bytes(), data)
            self.assertFalse((stage / "escape").exists())
            self.assertFalse((target / "escape").exists())
            self.assertFalse((root / "escape").exists())
            with patch.object(opencv, "download_fixed") as download:
                with self.assertRaises((ValueError, OSError)):
                    opencv.install_project_fresh(root)
                download.assert_not_called()

    def test_exact_official_pin_and_static_abi_set(self):
        self.assertEqual(opencv.OPENCV_TAG, "v34")
        self.assertEqual(opencv.OPENCV_UPSTREAM_COMMIT, "ba8975050b76ced3ff62c497575cf8145b8fc39c")
        self.assertEqual(opencv.OPENCV_URL, "https://github.com/nihui/opencv-mobile/releases/download/v34/opencv-mobile-4.12.0-android.zip")
        self.assertEqual(opencv.OPENCV_SIZE, 19462316)
        self.assertEqual(opencv.OPENCV_SHA256, "d2561021f763ec45b81ebf20681460f9bbcde5c97ac0af9a367c1e3c82caf56a")
        self.assertEqual(opencv.OPENCV_PREFIX, "opencv-mobile-4.12.0-android")
        self.assertEqual(opencv.ABIS, ("armeabi-v7a", "arm64-v8a", "x86", "x86_64"))

    def test_exact_shared_primitives_keep_original_ncnn_identity(self):
        first = opencv.load_common()
        second = opencv.load_common()
        self.assertIsNot(first, second)
        for shared in (first, second):
            self.assertEqual(shared.NCNN_SIZE, 40701701)
            self.assertEqual(shared.NCNN_SHA256, "6e0c5f9b397faf32b923de2ef6210af9bf375851869dceff06a8005331981086")
            self.assertEqual(shared.FINAL_NAME, "ncnn-android-vulkan")

    def test_wrong_shared_source_bytes_deny_before_execution(self):
        with tempfile.TemporaryDirectory() as temp:
            p = Path(temp).resolve()
            script = p / "stage_opencv_archive.py"
            script.write_bytes(b"fixture")
            code = b'raise AssertionError("must never execute")\n'
            (p / "stage_ncnn_archive.py").write_bytes(code.ljust(opencv.COMMON_BYTES, b" "))
            with patch.object(opencv, "__file__", str(script)):
                with self.assertRaises(ValueError):
                    opencv.load_common()

    def test_fifo_shared_source_denied_without_writer_or_execution(self):
        with tempfile.TemporaryDirectory() as temp:
            p = Path(temp).resolve()
            script = p / "stage_opencv_archive.py"
            script.write_bytes(b"fixture")
            fifo = p / "stage_ncnn_archive.py"
            os.mkfifo(fifo, mode=0o600)
            with patch.object(opencv, "__file__", str(script)):
                with self.assertRaises(ValueError):
                    opencv.load_common()
            self.assertTrue(fifo.is_fifo())

    def test_fixed_download_command_and_file_limit_no_network(self):
        stream = io.BytesIO()
        with patch.object(opencv.subprocess, "run") as run:
            opencv.download_fixed(stream)
            run.assert_called_once()
            args, kwargs = run.call_args
            self.assertEqual(args[0], [
                "/usr/bin/curl", "--disable", "--fail", "--silent", "--show-error", "--location",
                "--proto", "=https", "--proto-redir", "=https", "--max-redirs", "5", "--connect-timeout", "15",
                "--max-time", "180", "--max-filesize", "19462316", "--url", opencv.OPENCV_URL])
            self.assertIs(kwargs["stdout"], stream)
            self.assertEqual(kwargs["stdin"], subprocess.DEVNULL)
            self.assertEqual(kwargs["stderr"], subprocess.DEVNULL)
            self.assertEqual(kwargs["timeout"], 190)
            self.assertIs(kwargs["check"], True)
            with patch.object(resource, "setrlimit") as limiter:
                kwargs["preexec_fn"]()
                limiter.assert_called_once_with(resource.RLIMIT_FSIZE, (19462316, 19462316))

    def test_fresh_layout_publishes_only_v34_preserving_ncnn_and_eigen(self):
        data = make_zip()
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp).resolve()
            cpp, target = self.project(root)
            for other in ("ncnn-android-vulkan", "eigen3"):
                (target / other).mkdir()
                (target / other / "keep").write_bytes(other.encode("ascii"))
            self.fixture(root, data)
            self.assertEqual(set(p.name for p in target.iterdir()), {opencv.FINAL_NAME, "ncnn-android-vulkan", "eigen3"})
            for name, content in valid_members().items():
                self.assertEqual((target / opencv.FINAL_NAME / name).read_bytes(), content)
            for other in ("ncnn-android-vulkan", "eigen3"):
                self.assertEqual((target / other / "keep").read_bytes(), other.encode("ascii"))
            self.assertEqual((cpp / "CMakeLists.txt").read_bytes(), b"synthetic anchor")

    def test_absent_third_party_creates_only_fixed_leaf(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp).resolve()
            cpp, target = self.project(root, target=False)
            self.fixture(root, make_zip())
            self.assertEqual(set(p.name for p in cpp.iterdir()), {"CMakeLists.txt", "third_party"})
            self.assertEqual(list(target.iterdir()), [target / opencv.FINAL_NAME])

    def test_wrong_size_or_digest_holds_before_extraction(self):
        data = make_zip()
        for pin_size, pin_hash in ((len(data)+1, sha(data)), (len(data), "0"*64)):
            with self.subTest(pin_size=pin_size), tempfile.TemporaryDirectory() as temp:
                root = Path(temp).resolve()
                _, target = self.project(root)
                with self.assertRaises((ValueError, OSError)):
                    self.fixture(root, data, pin_size=pin_size, pin_hash=pin_hash)
                self.assertFalse((target / opencv.FINAL_NAME).exists())
                stage = target / opencv.STAGE_NAME
                self.assertEqual(list(stage.iterdir()), [stage / opencv.ARCHIVE_NAME])
                self.assertEqual((stage / opencv.ARCHIVE_NAME).read_bytes(), data)

    def test_missing_or_unknown_abi_layout_holds(self):
        self.denied_layout({name: None for name in valid_members()
                            if "armeabi-v7a" in name})
        self.denied_layout({"sdk/native/staticlibs/riscv64/libopencv_core.a": b"!<arch>\nfixture"})

    def test_missing_required_header_holds(self):
        self.denied_layout({"sdk/native/jni/include/opencv2/imgproc.hpp": None})

    def test_wrong_or_duplicate_version_holds(self):
        path = "sdk/native/jni/include/opencv2/core/version.hpp"
        good = valid_members()[path]
        self.denied_layout({path: good.replace(b"MINOR    12", b"MINOR    10")})
        self.denied_layout({path: good + b"#define CV_VERSION_MINOR 12\n"})

    def test_wrong_or_duplicate_minimum_api_holds(self):
        path = "sdk/native/jni/abi-arm64-v8a/OpenCVConfig.cmake"
        self.denied_layout({path: b'set(OpenCV_ANDROID_NATIVE_API_LEVEL "31")\n'})
        self.denied_layout({path: b'set(OpenCV_ANDROID_NATIVE_API_LEVEL "21")\nset(OpenCV_ANDROID_NATIVE_API_LEVEL "21")\n'})

    def test_missing_or_nonarchive_static_library_holds(self):
        path = "sdk/native/staticlibs/x86_64/libopencv_imgproc.a"
        self.denied_layout({path: None})
        self.denied_layout({path: b"not archive data"})

    def test_traversal_holds_without_external_write(self):
        self.denied_layout({"../escape": b"fixture only"})

    def test_existing_or_stale_destination_never_downloads(self):
        for name in (opencv.FINAL_NAME, opencv.STAGE_NAME):
            with self.subTest(name=name), tempfile.TemporaryDirectory() as temp:
                root = Path(temp).resolve()
                _, target = self.project(root)
                (target / name).mkdir()
                (target / name / "keep").write_bytes(b"old")
                with patch.object(opencv, "download_fixed") as download:
                    with self.assertRaises((ValueError, OSError)):
                        opencv.install_project_fresh(root)
                    download.assert_not_called()
                self.assertEqual(list(target.iterdir()), [target / name])
                self.assertEqual((target / name / "keep").read_bytes(), b"old")

    def test_linked_leaf_and_parent_deny_without_download(self):
        for linked in ("app", "third_party"):
            with self.subTest(linked=linked), tempfile.TemporaryDirectory() as temp:
                parent = Path(temp).resolve()
                root = parent / "project"
                root.mkdir()
                outside = parent / "outside"
                outside.mkdir()
                sentinel = outside / "keep"
                sentinel.write_bytes(b"old")
                if linked == "app":
                    (root / "app").symlink_to(outside, target_is_directory=True)
                else:
                    _, target = self.project(root, target=False)
                    target.symlink_to(outside, target_is_directory=True)
                with patch.object(opencv, "download_fixed") as download:
                    with self.assertRaises((ValueError, OSError)):
                        opencv.install_project_fresh(root)
                    download.assert_not_called()
                self.assertEqual(list(outside.iterdir()), [sentinel])
                self.assertEqual(sentinel.read_bytes(), b"old")

    def test_racing_destination_preserved_without_overwrite(self):
        data = make_zip()
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp).resolve()
            _, target = self.project(root)
            final = target / opencv.FINAL_NAME
            with self.assertRaises((ValueError, OSError)):
                self.fixture(root, data, race=final)
            self.assertEqual(list(final.iterdir()), [final / "keep"])
            self.assertEqual((final / "keep").read_bytes(), b"old")
            self.assertEqual((target / opencv.STAGE_NAME / opencv.ARCHIVE_NAME).read_bytes(), data)
