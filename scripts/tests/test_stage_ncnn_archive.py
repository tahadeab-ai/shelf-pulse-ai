"""Synthetic NCNN archive admission tests; no official archives or network."""
import hashlib
import io
import os
from pathlib import Path
import stat
import subprocess
import tempfile
import unittest
from unittest.mock import patch
import warnings
import zipfile

from scripts import stage_ncnn_archive as ncnn


PREFIX = ncnn.NCNN_PREFIX


def zip_bytes(entries):
    stream = io.BytesIO()
    with warnings.catch_warnings():
        warnings.simplefilter("ignore", UserWarning)  # intentional duplicate fixture
        with zipfile.ZipFile(stream, "w", compression=zipfile.ZIP_STORED) as archive:
            for name, data in entries:
                archive.writestr(name, data)
    return stream.getvalue()


def sha(data):
    return hashlib.sha256(data).hexdigest()


def valid_zip():
    return zip_bytes([
        (PREFIX + "/", b""),
        (PREFIX + "/include/", b""),
        (PREFIX + "/include/test.h", b"synthetic header"),
        (PREFIX + "/arm64-v8a/lib/libncnn.a", b"synthetic library"),
    ])


class ArchiveAdmissionTest(unittest.TestCase):
    def extract(self, data, destination, **limits):
        ncnn.extract_verified(io.BytesIO(data), destination, len(data), sha(data), PREFIX, **limits)

    def assert_denied_before_extraction(self, data, **limits):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            with self.assertRaises((ncnn.Hold, zipfile.BadZipFile)):
                self.extract(data, root, **limits)
            self.assertEqual(list(root.iterdir()), [])

    def test_exact_official_pin(self):
        self.assertEqual(ncnn.NCNN_SIZE, 40_701_701)
        self.assertEqual(ncnn.NCNN_SHA256, "6e0c5f9b397faf32b923de2ef6210af9bf375851869dceff06a8005331981086")
        self.assertEqual(ncnn.NCNN_URL, "https://github.com/Tencent/ncnn/releases/download/20261020/ncnn-20261020-android-vulkan.zip")

    def test_valid_explicit_and_implicit_directories(self):
        data = valid_zip()
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            self.extract(data, root)
            self.assertEqual((root / PREFIX / "include/test.h").read_bytes(), b"synthetic header")
            self.assertEqual((root / PREFIX / "arm64-v8a/lib/libncnn.a").read_bytes(), b"synthetic library")
            self.assertEqual(sorted(str(p.relative_to(root)) for p in root.rglob("*") if p.is_file()),
                             [PREFIX + "/arm64-v8a/lib/libncnn.a", PREFIX + "/include/test.h"])

    def test_wrong_size_and_hash_deny_before_any_output(self):
        data = valid_zip()
        for size, digest in [(len(data) - 1, sha(data)), (len(data) + 1, sha(data)), (len(data), "0" * 64)]:
            with self.subTest(size=size, digest=digest), tempfile.TemporaryDirectory() as temp:
                root = Path(temp)
                with self.assertRaises(ncnn.Hold):
                    ncnn.extract_verified(io.BytesIO(data), root, size, digest, PREFIX)
                self.assertEqual(list(root.iterdir()), [])

    def test_bad_hash_grammar_denies(self):
        with self.assertRaises(ncnn.Hold):
            ncnn.authenticate(io.BytesIO(b"x"), 1, "A" * 64)

    def test_digest_matching_non_zip_denies(self):
        self.assert_denied_before_extraction(b"synthetic non-zip")

    def test_reject_unsafe_path_components(self):
        for name in [PREFIX + "/../escape", "/" + PREFIX + "/file", PREFIX + "/./file",
                     PREFIX + "//file", PREFIX + "/\\foreign", "other/file", PREFIX + "/a:b",
                     PREFIX + "/file ", PREFIX + "/" + "a" * 129]:
            with self.subTest(name=name):
                self.assert_denied_before_extraction(zip_bytes([(name, b"x")]))

    def test_embedded_nul_central_name_denies(self):
        name = PREFIX + "/fileZtail"
        data = zip_bytes([(name, b"x")])
        bad = data.replace(name.encode(), (PREFIX + "/file").encode() + b"\x00tail")
        self.assertEqual(len(bad), len(data))
        self.assertNotEqual(bad, data)
        self.assert_denied_before_extraction(bad)

    def test_exact_duplicate_casefold_and_implicit_parent_collision(self):
        for entries in [
            [(PREFIX + "/x", b"a"), (PREFIX + "/x", b"b")],
            [(PREFIX + "/X", b"a"), (PREFIX + "/x", b"b")],
            [(PREFIX + "/A/x", b"a"), (PREFIX + "/a/y", b"b")],
        ]:
            with self.subTest(entries=entries):
                self.assert_denied_before_extraction(zip_bytes(entries))

    def test_file_ancestor_conflict_denies(self):
        self.assert_denied_before_extraction(zip_bytes([
            (PREFIX + "/x", b"a"), (PREFIX + "/x/y", b"b")]))

    def test_symlink_special_file_and_type_disagreement_deny(self):
        for mode in (stat.S_IFLNK, stat.S_IFIFO, stat.S_IFCHR, stat.S_IFDIR):
            info = zipfile.ZipInfo(PREFIX + "/file")
            info.create_system = 3
            info.external_attr = (mode | 0o777) << 16
            with self.subTest(mode=mode):
                self.assert_denied_before_extraction(zip_bytes([(info, b"x")]))

    def test_entry_single_file_and_total_bounds(self):
        data = zip_bytes([(PREFIX + "/a", b"1234"), (PREFIX + "/b", b"5678")])
        for limits in [{"max_entries": 1}, {"max_file": 3}, {"max_total": 7}]:
            with self.subTest(limits=limits):
                self.assert_denied_before_extraction(data, **limits)

    def test_corrupt_payload_is_not_a_successful_extraction(self):
        data = zip_bytes([(PREFIX + "/file", b"unique payload")])
        changed = data.replace(b"unique payload", b"wrong! payload")
        self.assertNotEqual(changed, data)
        self.assertEqual(len(changed), len(data))
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            with self.assertRaises(zipfile.BadZipFile):
                self.extract(changed, root)
            # Output may be retained under the private stage; no final
            # publication occurs in this pure operation.
            self.assertFalse((root / ncnn.FINAL_NAME).exists())

    def test_existing_extraction_root_not_overwritten(self):
        data = valid_zip()
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            existing = root / PREFIX
            existing.mkdir()
            (existing / "sentinel").write_bytes(b"keep")
            with self.assertRaises(FileExistsError):
                self.extract(data, root)
            self.assertEqual((existing / "sentinel").read_bytes(), b"keep")
            self.assertEqual(list(existing.iterdir()), [existing / "sentinel"])


@unittest.skipUnless(os.name == "posix" and __import__("sys").platform == "linux", "Linux staging contract")
class FreshInstallTest(unittest.TestCase):
    def fixture_download(self, data, collision=None):
        def write(stream):
            stream.write(data)
            stream.flush()
            if collision is not None:
                collision.mkdir()
                (collision / "sentinel").write_bytes(b"keep")
        return write

    def project_tree(self, root):
        cpp = root / "app/src/main/cpp"
        cpp.mkdir(parents=True)
        (cpp / "CMakeLists.txt").write_bytes(b"synthetic tracked anchor")
        return cpp

    def install_project_fixture(self, root, data):
        with patch.object(ncnn, "NCNN_SIZE", len(data)), patch.object(
                ncnn, "NCNN_SHA256", sha(data)), patch.object(
                ncnn, "download_fixed", self.fixture_download(data)):
            ncnn.install_project_fresh(root)

    def test_project_absent_leaf_creates_only_fixed_target(self):
        data = valid_zip()
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp).resolve()
            cpp = self.project_tree(root)
            self.install_project_fixture(root, data)
            target = cpp / "third_party"
            self.assertEqual((target / ncnn.FINAL_NAME / "include/test.h").read_bytes(), b"synthetic header")
            self.assertEqual((cpp / "CMakeLists.txt").read_bytes(), b"synthetic tracked anchor")
            self.assertEqual(sorted(p.name for p in cpp.iterdir()), ["CMakeLists.txt", "third_party"])
            self.assertEqual(list(target.iterdir()), [target / ncnn.FINAL_NAME])

    def test_project_existing_plain_leaf_preserves_unrelated_objects(self):
        data = valid_zip()
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp).resolve()
            cpp = self.project_tree(root)
            target = cpp / "third_party"
            target.mkdir()
            (target / "unrelated").write_bytes(b"keep")
            self.install_project_fixture(root, data)
            self.assertEqual((target / "unrelated").read_bytes(), b"keep")
            self.assertEqual((target / ncnn.FINAL_NAME / "include/test.h").read_bytes(), b"synthetic header")

    def test_project_symlink_ancestor_denies_without_leaf_or_download(self):
        components = ["app", "src", "main", "cpp"]
        for i, component in enumerate(components):
            with self.subTest(component=component), tempfile.TemporaryDirectory() as temp:
                root = Path(temp).resolve() / "project"
                root.mkdir()
                before = root.joinpath(*components[:i])
                before.mkdir(parents=True, exist_ok=True)
                external = Path(temp).resolve() / "external"
                external.mkdir()
                outside_cpp = external.joinpath(*components[i + 1:])
                outside_cpp.mkdir(parents=True, exist_ok=True)
                (outside_cpp / "CMakeLists.txt").write_bytes(b"outside anchor")
                (before / component).symlink_to(external, target_is_directory=True)
                with patch.object(ncnn, "download_fixed") as download:
                    with self.assertRaises((ncnn.Hold, OSError)):
                        ncnn.install_project_fresh(root)
                    download.assert_not_called()
                self.assertFalse((outside_cpp / "third_party").exists())
                self.assertEqual(list(outside_cpp.iterdir()), [outside_cpp / "CMakeLists.txt"])
                self.assertTrue((before / component).is_symlink())

    def test_project_symlink_leaf_denies_without_external_mutation(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp).resolve() / "project"
            root.mkdir()
            cpp = self.project_tree(root)
            external = Path(temp).resolve() / "external"
            external.mkdir()
            (external / "keep").write_bytes(b"keep")
            (cpp / "third_party").symlink_to(external, target_is_directory=True)
            with patch.object(ncnn, "download_fixed") as download:
                with self.assertRaises((ncnn.Hold, OSError)):
                    ncnn.install_project_fresh(root)
                download.assert_not_called()
            self.assertEqual(list(external.iterdir()), [external / "keep"])
            self.assertEqual((external / "keep").read_bytes(), b"keep")
            self.assertTrue((cpp / "third_party").is_symlink())

    def test_project_missing_tracked_parent_denies_without_mkdir(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp).resolve()
            main = root / "app/src/main"
            main.mkdir(parents=True)
            with patch.object(ncnn, "download_fixed") as download:
                with self.assertRaises((ncnn.Hold, OSError)):
                    ncnn.install_project_fresh(root)
                download.assert_not_called()
            self.assertEqual(list(main.iterdir()), [])

    def test_project_missing_or_linked_cmake_anchor_denies_without_leaf(self):
        for linked in (False, True):
            with self.subTest(linked=linked), tempfile.TemporaryDirectory() as temp:
                root = Path(temp).resolve()
                cpp = root / "app/src/main/cpp"
                cpp.mkdir(parents=True)
                if linked:
                    external = root / "external"
                    external.write_bytes(b"outside")
                    (cpp / "CMakeLists.txt").symlink_to(external)
                with patch.object(ncnn, "download_fixed") as download:
                    with self.assertRaises((ncnn.Hold, OSError)):
                        ncnn.install_project_fresh(root)
                    download.assert_not_called()
                self.assertFalse((cpp / "third_party").exists())

    def test_existing_final_and_stale_stage_deny_before_download(self):
        for name in (ncnn.FINAL_NAME, ncnn.STAGE_NAME):
            with self.subTest(name=name), tempfile.TemporaryDirectory() as temp:
                root = Path(temp).resolve()
                existing = root / name
                existing.mkdir()
                (existing / "sentinel").write_bytes(b"keep")
                with patch.object(ncnn, "download_fixed") as download:
                    with self.assertRaises(ncnn.Hold):
                        ncnn.install_fresh(root)
                    download.assert_not_called()
                self.assertEqual((existing / "sentinel").read_bytes(), b"keep")
                self.assertEqual(list(root.iterdir()), [existing])

    def test_destination_symlink_denies_before_download(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp).resolve()
            outside = root / "other"
            outside.mkdir()
            (outside / "sentinel").write_bytes(b"keep")
            (root / ncnn.FINAL_NAME).symlink_to(outside, target_is_directory=True)
            with patch.object(ncnn, "download_fixed") as download:
                with self.assertRaises(ncnn.Hold):
                    ncnn.install_fresh(root)
                download.assert_not_called()
            self.assertEqual((outside / "sentinel").read_bytes(), b"keep")
            self.assertTrue((root / ncnn.FINAL_NAME).is_symlink())

    def test_fixed_https_command_and_bounds_without_network(self):
        stream = io.BytesIO()
        with patch.object(subprocess, "run") as run:
            ncnn.download_fixed(stream)
        command = run.call_args.args[0]
        kwargs = run.call_args.kwargs
        self.assertEqual(command, ["/usr/bin/curl", "--disable", "--fail", "--silent", "--show-error",
                                  "--location", "--proto", "=https", "--proto-redir", "=https",
                                  "--max-redirs", "5", "--connect-timeout", "15", "--max-time", "180",
                                  "--max-filesize", str(ncnn.NCNN_SIZE), "--url", ncnn.NCNN_URL])
        self.assertIs(kwargs["stdout"], stream)
        self.assertEqual(kwargs["stdin"], subprocess.DEVNULL)
        self.assertEqual(kwargs["stderr"], subprocess.DEVNULL)
        self.assertEqual(kwargs["timeout"], 190)
        self.assertTrue(kwargs["check"])
        self.assertTrue(callable(kwargs["preexec_fn"]))
        import resource
        with patch.object(resource, "setrlimit") as limit:
            kwargs["preexec_fn"]()
        limit.assert_called_once_with(resource.RLIMIT_FSIZE, (ncnn.NCNN_SIZE, ncnn.NCNN_SIZE))

    def install_fixture(self, root, data, expected_hash=None, collision=None):
        with patch.object(ncnn, "NCNN_SIZE", len(data)), patch.object(
                ncnn, "NCNN_SHA256", expected_hash or sha(data)), patch.object(
                ncnn, "download_fixed", self.fixture_download(data, collision)):
            ncnn.install_fresh(root)

    def test_synthetic_fresh_atomic_publication_and_exact_cleanup(self):
        data = valid_zip()
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp).resolve()
            self.install_fixture(root, data)
            self.assertEqual((root / ncnn.FINAL_NAME / "include/test.h").read_bytes(), b"synthetic header")
            self.assertFalse((root / ncnn.STAGE_NAME).exists())
            self.assertEqual(list(root.iterdir()), [root / ncnn.FINAL_NAME])

    def test_bad_digest_retains_only_owned_stage_and_blocks_retry(self):
        data = valid_zip()
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp).resolve()
            with self.assertRaises(ncnn.Hold):
                self.install_fixture(root, data, expected_hash="0" * 64)
            stage = root / ncnn.STAGE_NAME
            self.assertEqual((stage / ncnn.ARCHIVE_NAME).read_bytes(), data)
            self.assertEqual(list(stage.iterdir()), [stage / ncnn.ARCHIVE_NAME])
            self.assertFalse((root / ncnn.FINAL_NAME).exists())
            with patch.object(ncnn, "download_fixed") as download:
                with self.assertRaises(ncnn.Hold):
                    ncnn.install_fresh(root)
                download.assert_not_called()

    def test_download_failure_retains_partial_and_no_destination(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp).resolve()
            def partial(stream):
                stream.write(b"partial")
                stream.flush()
                raise subprocess.CalledProcessError(1, ["/usr/bin/curl"])
            with patch.object(ncnn, "download_fixed", partial):
                with self.assertRaises(subprocess.CalledProcessError):
                    ncnn.install_fresh(root)
            self.assertEqual((root / ncnn.STAGE_NAME / ncnn.ARCHIVE_NAME).read_bytes(), b"partial")
            self.assertFalse((root / ncnn.FINAL_NAME).exists())

    def test_racing_destination_is_not_replaced(self):
        data = valid_zip()
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp).resolve()
            final = root / ncnn.FINAL_NAME
            with self.assertRaises(ncnn.Hold):
                self.install_fixture(root, data, collision=final)
            self.assertEqual((final / "sentinel").read_bytes(), b"keep")
            self.assertEqual(list(final.iterdir()), [final / "sentinel"])
            stage = root / ncnn.STAGE_NAME
            self.assertEqual((stage / ncnn.ARCHIVE_NAME).read_bytes(), data)
            self.assertEqual((stage / PREFIX / "include/test.h").read_bytes(), b"synthetic header")


if __name__ == "__main__":
    unittest.main()
