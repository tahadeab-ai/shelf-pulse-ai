"""Synthetic ZIP transport adapter cases; no remote archive or network."""
import hashlib
import io
from pathlib import Path
import stat
import struct
import tempfile
import unittest
from unittest.mock import patch
import warnings
import zipfile
import zlib

from scripts import stage_eigen_archive as adapter
from scripts import stage_eigen_tree as eigen
from scripts.tests.test_stage_eigen_tree import fixture

PREFIX = "eigen-synthetic"


def metadata_pins(files, tree_pins):
    rows = b"".join((("100755" if name in tree_pins["EXECUTABLE_HEADER_OBJECTS"] else "100644") +
                     " blob " + eigen.git_oid("blob", value) + "\t" + name + "\0").encode("ascii")
                    for name, value in sorted(files.items()))
    dirs = {tuple(name.split("/")[:index]) for name in files
            for index in range(1, len(name.split("/")))}
    return dict(EXPECTED_FILES=len(files), EXPECTED_DIRS=len(dirs),
                EXPECTED_METADATA_BYTES=len(rows),
                EXPECTED_METADATA_SHA256=hashlib.sha256(rows).hexdigest())


def member(name, value, mode=stat.S_IFREG | 0o644):
    item = zipfile.ZipInfo(PREFIX + "/" + name)
    item.create_system = 3
    item.external_attr = mode << 16
    if stat.S_ISDIR(mode):
        item.external_attr |= 0x10
        item.compress_type = zipfile.ZIP_STORED
    else:
        item.compress_type = zipfile.ZIP_DEFLATED
    return item, value


def archive_bytes(files, commit, *, omit_dir=None, omit_file=None, extra=(), comment=None):
    out = io.BytesIO()
    dirs = {"/".join(name.split("/")[:index]) + "/" for name in files
            for index in range(1, len(name.split("/")))}
    with warnings.catch_warnings():
        warnings.simplefilter("ignore", UserWarning)  # explicit duplicate fixture
        with zipfile.ZipFile(out, "w") as archive:
            archive.comment = commit.encode("ascii") if comment is None else comment
            archive.writestr(*member("", b"", stat.S_IFDIR | 0o755))
            for name in sorted(dirs):
                if name != omit_dir:
                    archive.writestr(*member(name, b"", stat.S_IFDIR | 0o755))
            for name, value in sorted(files.items()):
                if name != omit_file:
                    archive.writestr(*member(name, value, stat.S_IFREG | 0o755))
            for item, value in extra:
                archive.writestr(item, value)
    return out.getvalue()


class EigenArchiveReceiptTest(unittest.TestCase):
    def setUp(self):
        import os
        old = os.umask(0o077)
        self.addCleanup(os.umask, old)

    def deny(self, raw, tree_pins, archive_pins):
        with tempfile.TemporaryDirectory() as temp:
            parent = Path(temp).resolve()
            with patch.multiple(eigen, **tree_pins), patch.multiple(adapter, **archive_pins):
                with self.assertRaises((ValueError, OSError, zipfile.BadZipFile, zlib.error, NotImplementedError)):
                    adapter.materialize_archive_candidate(parent, raw)
            self.assertEqual(list(parent.iterdir()), [])

    def test_official_archive_url_and_all_selected_metadata_digest_exact(self):
        self.assertEqual(adapter.ARCHIVE_URL, "https://gitlab.com/api/v4/projects/libeigen%2Feigen/repository/archive.zip?sha=3147391d946bb4b6c68edd901f2add6ac1f31f8c&include_lfs_blobs=false")
        self.assertEqual(adapter.EXPECTED_FILES, 344)
        self.assertEqual(adapter.EXPECTED_DIRS, 48)
        self.assertEqual(adapter.EXPECTED_METADATA_BYTES, 30201)
        self.assertEqual(adapter.EXPECTED_METADATA_SHA256, "fb8eb045785452783aba950df9aa053c8e657b98f44c52733c01a47f942b0bc2")

    def test_exact_synthetic_tree_archives_only_selected_nonexecutable_files(self):
        receipts, pins, files, _ = fixture(executable_header=True)
        archive_pins = metadata_pins(files, pins)
        raw = archive_bytes(files, pins["COMMIT"], extra=[member("README.md", b"never open")])
        with tempfile.TemporaryDirectory() as temp, patch.multiple(eigen, **pins), patch.multiple(adapter, **archive_pins):
            parent = Path(temp).resolve()
            original_open = zipfile.ZipFile.open
            observed = []
            def watch(archive, item, *args, **kwargs):
                observed.append(item.filename)
                return original_open(archive, item, *args, **kwargs)
            with patch.object(zipfile.ZipFile, "open", watch), patch.object(
                    eigen, "check_commit", side_effect=AssertionError("no fabricated commit")):
                result = adapter.materialize_archive_candidate(parent, raw)
            candidate = parent / eigen.CANDIDATE
            self.assertEqual(set(observed), {PREFIX + "/" + name for name in files})
            actual = {str(path.relative_to(candidate)): path for path in candidate.rglob("*") if path.is_file()}
            self.assertEqual(set(actual), set(files))
            for name, path in actual.items():
                self.assertEqual(path.read_bytes(), files[name])
                self.assertEqual(stat.S_IMODE(path.stat().st_mode), 0o600)
            # Existing Git object route yields the identical verified receipt;
            # archive route does not fabricate or call check_commit.
            expected_files, expected_digest = eigen.checked_files(*receipts)
            self.assertEqual(result, dict(files=len(expected_files), bytes=sum(len(v) for _, v in expected_files),
                                         sha256=expected_digest, tree=pins["EIGEN_TREE"], license_files=7, candidate_only=True))

    def test_wrong_archive_comment_or_raw_bounds_denied_without_write(self):
        _, pins, files, _ = fixture()
        ap = metadata_pins(files, pins)
        good = archive_bytes(files, pins["COMMIT"])
        for raw in (b"", bytearray(good), good[:-1],
                    archive_bytes(files, pins["COMMIT"], comment=b"0" * 40), good + b"tail"):
            with self.subTest(length=len(raw)):
                self.deny(raw, pins, ap)
        self.deny(good, pins, dict(ap, MAX_ARCHIVE=len(good) - 1))

    def test_central_count_offset_and_single_disk_bounds_denied(self):
        _, pins, files, _ = fixture()
        ap = metadata_pins(files, pins)
        raw = archive_bytes(files, pins["COMMIT"])
        end = len(raw) - 62
        count = struct.unpack_from("<H", raw, end + 10)[0]
        for offset, fmt, value in ((4, "<H", 1), (8, "<H", count-1),
                                   (10, "<H", count+1), (12, "<L", 0), (16, "<L", 0)):
            damaged = bytearray(raw)
            struct.pack_into(fmt, damaged, end + offset, value)
            self.deny(bytes(damaged), pins, ap)
        self.deny(raw, pins, dict(ap, MAX_MEMBERS=count-1))

    def test_changed_bytes_wrong_selected_metadata_and_tree_denied(self):
        _, pins, files, _ = fixture()
        ap = metadata_pins(files, pins)
        altered = dict(files, **{"Eigen/Dense": b"changed actual object\n"})
        spoof = archive_bytes(altered, pins["COMMIT"])
        self.deny(spoof, pins, ap)
        # Even a recomputed archive inventory alone cannot replace the
        # independently fixed canonical Git subtree.
        self.deny(spoof, pins, metadata_pins(altered, pins))
        good = archive_bytes(files, pins["COMMIT"])
        self.deny(good, pins, dict(ap, EXPECTED_METADATA_BYTES=ap["EXPECTED_METADATA_BYTES"]+1))

    def test_missing_required_selected_file_or_notice_and_directory_denied(self):
        _, pins, files, _ = fixture()
        ap = metadata_pins(files, pins)
        for missing in ("Eigen/Dense", "COPYING.MPL2", "Eigen/src/Core/zero"):
            self.deny(archive_bytes(files, pins["COMMIT"], omit_file=missing), pins, ap)
        self.deny(archive_bytes(files, pins["COMMIT"], omit_dir="Eigen/src/"), pins, ap)

    def test_extra_selected_file_empty_directory_and_case_alias_denied(self):
        _, pins, files, _ = fixture()
        ap = metadata_pins(files, pins)
        for item in (member("Eigen/unknown", b"x"), member("Eigen/extra/", b"", stat.S_IFDIR | 0o755),
                     member("eigen/Dense", b"x"), member("copying.mpl2", b"x")):
            self.deny(archive_bytes(files, pins["COMMIT"], extra=[item]), pins, ap)

    def test_duplicate_traversal_foreign_root_and_symlink_denied(self):
        _, pins, files, _ = fixture()
        ap = metadata_pins(files, pins)
        foreign = zipfile.ZipInfo("foreign/extra")
        for item in (member("Eigen/Dense", files["Eigen/Dense"]),
                     member("../outside", b"x"), (foreign, b"x"),
                     member("Eigen/bad", b"outside", stat.S_IFLNK | 0o777),
                     member("unselected-link", b"outside", stat.S_IFLNK | 0o777),
                     member("unselected\\path", b"x")):
            self.deny(archive_bytes(files, pins["COMMIT"], extra=[item]), pins, ap)

    def test_selected_size_total_and_member_crc_denied(self):
        _, pins, files, _ = fixture()
        ap = metadata_pins(files, pins)
        raw = archive_bytes(files, pins["COMMIT"])
        with tempfile.TemporaryDirectory() as temp, patch.multiple(eigen, **pins), patch.multiple(adapter, **ap):
            parent = Path(temp).resolve()
            for limits in (dict(MAX_FILE=1), dict(MAX_TOTAL=1)):
                with patch.multiple(eigen, **limits), self.assertRaises(ValueError):
                    adapter.materialize_archive_candidate(parent, raw)
                self.assertEqual(list(parent.iterdir()), [])
        with zipfile.ZipFile(io.BytesIO(raw)) as archive:
            info = archive.getinfo(PREFIX + "/Eigen/Dense")
            offset = info.header_offset
        damaged = bytearray(raw)
        n, e = struct.unpack_from("<2H", raw, offset+26)
        damaged[offset+30+n+e] ^= 0xff
        self.deny(bytes(damaged), pins, ap)

    def test_self_consistent_wrong_version_denied_and_never_calls_raw_commit_check(self):
        _, pins, files, _ = fixture(bad_version=True)
        raw = archive_bytes(files, pins["COMMIT"])
        with patch.object(eigen, "check_commit", side_effect=AssertionError("no fabricated commit")):
            self.deny(raw, pins, metadata_pins(files, pins))

    def test_existing_candidate_preserved_no_overwrite(self):
        _, pins, files, _ = fixture()
        with tempfile.TemporaryDirectory() as temp, patch.multiple(eigen, **pins), patch.multiple(adapter, **metadata_pins(files, pins)):
            parent = Path(temp).resolve()
            candidate = parent / eigen.CANDIDATE
            candidate.mkdir(mode=0o700)
            unknown = candidate / "existing"
            unknown.write_bytes(b"preserve")
            with self.assertRaises(OSError):
                adapter.materialize_archive_candidate(parent, archive_bytes(files, pins["COMMIT"]))
            self.assertEqual(list(candidate.iterdir()), [unknown])
            self.assertEqual(unknown.read_bytes(), b"preserve")
