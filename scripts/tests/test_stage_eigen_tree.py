"""Synthetic canonical Git object receipts; no Git subprocess or network."""
import hashlib
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from scripts import stage_eigen_tree as eigen

# Metadata only: exact GitLab official root entry names, modes and object IDs
# independently serialized from the 31 root-tree API rows at the pinned commit.
OFFICIAL_ROOT = bytes.fromhex(
    "313030363434202e67697469676e6f726500f6ab76fdadf4d5f19c6b124909175d3f509b4c33313030363434202e6769"
    "746c61622d63692e796d6c00e5a3c00af94389f19d96d5ea2712c74477955e793430303030202e6769746c61620070eb"
    "9de164b7c0d621cce0668d8e5bb9b298c273313030363434202e6867656f6c005327df161536cc2b12f8884e9935daac"
    "a82690b131303036343420434d616b654c697374732e74787400f3e69b845551d82198f70203c1b8bb356086d7d43130"
    "3036343420434f5059494e472e4150414348450061e948d2aaa3f7cd1db246b874d3b8ad1e8204fb3130303634342043"
    "4f5059494e472e425344008964ddfdd0effc65e8dd90ea1d8c411efb30e5fd31303036343420434f5059494e472e4750"
    "4c0094a9ed024d3859793618152ea559a168bbcbb5e231303036343420434f5059494e472e4c47504c004362b49151d7"
    "b34ef83b3067a8f9c9f877d72a0e31303036343420434f5059494e472e4d494e5041434b00132cc3f33fa7fd4169a92b"
    "05241db59c8428a7ab31303036343420434f5059494e472e4d504c320014e2f777f6c395e7e04ab4aa306bbcc4b0c112"
    "0e31303036343420434f5059494e472e524541444d4500de5b6321582327d85c88749388edf2576cd242c83130303634"
    "34204354657374436f6e6669672e636d616b65000ea24b8e3447872d8bbb08e574678af7ef4f937f3130303634342043"
    "54657374437573746f6d2e636d616b652e696e0089e487f05a0d19e336302e09747f6b94df43db033430303030204569"
    "67656e003a87d0dab1c11e5ca0a260a372ad9e2a07759e5d31303036343420494e5354414c4c004f717e9c21662d90f0"
    "8b13dbbc1ff5efc63771c331303036343420524541444d452e6d64009b40e9ed490cc37fbd5e17e9153187ef00a924d2"
    "34303030302062656e636800beef29658ea3e2a46a7ce727b8c293097388014a343030303020626c617300e231ed06fc"
    "37e2751bc779fc1f852d23e0a31ab23430303030206369003409b00f0f8feaad43fb55452fc1b99bc871c41134303030"
    "3020636d616b6500e11d083207a57fef22e09e697e58bab844dd2dcd34303030302064656275670048b354f6145aa8de"
    "3cc6725b716f27394f52950934303030302064656d6f7300bff17de4aa634f48cb0e4b78b4e71668391465a034303030"
    "3020646f63000b7c195f0f9e800b8d0c30107250b468d91b95bd31303036343420656967656e332e70632e696e003368"
    "a3aa1d4f6cf647632101d949d88427386a1d3430303030206661696c7465737400a5e76cac32a804f93df634452718a0"
    "bcdc2779ea3430303030206c617061636b00609bd6edcbf216d16e1323796b75fe1799f7012034303030302073637269"
    "70747300c53d0bb375ca98cc3dddf8459a785360f3356228313030363434207369676e61747572655f6f665f65696765"
    "6e335f6d61747269785f6c6962726172790080aaf4621fef3c9455f91c375926cad1ec62d52734303030302074657374"
    "0033cae662b976dbeffc2a1c124c6a10e749081d9f343030303020756e737570706f7274656400fe2718dcfa49ebb364"
    "fe4d574ae7500c07f2ffb7"
)


def oid(kind, value):
    return hashlib.sha1((kind + " " + str(len(value)) + "\0").encode("ascii") + value).hexdigest()


def tree(rows):
    packed = []
    for mode, name, object_id in sorted(rows, key=lambda row: row[1] + ("/" if row[0] == "40000" else "\0")):
        packed.append((mode + " " + name + "\0").encode("ascii") + bytes.fromhex(object_id))
    return b"".join(packed)


def fixture(*, bad_version=False, executable_header=False):
    files = {
        "Eigen/Dense": b"synthetic header only\n",
        "Eigen/src/Core/zero": b"",
        "Eigen/src/Core/util/Macros.h": (
            b"#define EIGEN_WORLD_VERSION 3\n#define EIGEN_MAJOR_VERSION " +
            (b"5" if bad_version else b"4") +
            b"\n#define EIGEN_MINOR_VERSION 0\n"
        ),
    }
    executable_path = "Eigen/src/Core/Assign_MKL.h"
    if executable_header:
        files[executable_path] = b"synthetic executable-mode metadata header only\n"
    for license_name in eigen.COPYING:
        files[license_name] = ("synthetic license " + license_name + "\n").encode("ascii")
    identifiers = {name: oid("blob", value) for name, value in files.items()}
    util = tree([("100644", "Macros.h", identifiers["Eigen/src/Core/util/Macros.h"])])
    core_rows = [("40000", "util", oid("tree", util)),
                 ("100644", "zero", identifiers["Eigen/src/Core/zero"])]
    if executable_header:
        core_rows.append(("100755", "Assign_MKL.h", identifiers[executable_path]))
    core = tree(core_rows)
    src = tree([("40000", "Core", oid("tree", core))])
    subtree = tree([("100644", "Dense", identifiers["Eigen/Dense"]), ("40000", "src", oid("tree", src))])
    licenses = {name: identifiers[name] for name in eigen.COPYING}
    root = tree([("40000", "Eigen", oid("tree", subtree)),
                 ("100644", "README.md", oid("blob", b"unselected metadata only\n"))] +
                [("100644", name, identifier) for name, identifier in licenses.items()])
    commit = ("tree " + oid("tree", root) + "\nauthor Fixture <fixture@invalid> 1 +0000\n"
              "committer Fixture <fixture@invalid> 1 +0000\n\nsynthetic object\n").encode("ascii")
    listing = b"".join((("100755" if executable_header and name == executable_path else "100644") +
                        " blob " + identifiers[name] + " " + str(len(value)).rjust(7) +
                        "\t" + name + "\0").encode("ascii") for name, value in sorted(files.items()))
    batch = b"".join((identifiers[name] + " blob " + str(len(value)) + "\n").encode("ascii") +
                     value + b"\n" for name, value in sorted(files.items()))
    pins = dict(COMMIT=oid("commit", commit), ROOT_TREE=oid("tree", root),
                ROOT_TREE_SHA256=hashlib.sha256(root).hexdigest(), EIGEN_TREE=oid("tree", subtree),
                EIGEN_TREE_SHA256=hashlib.sha256(subtree).hexdigest(), COPYING=licenses,
                EXECUTABLE_HEADER_OBJECTS={executable_path: identifiers[executable_path]} if executable_header else {})
    return (commit, root, listing, batch), pins, files, identifiers


class EigenReceiptTest(unittest.TestCase):
    def setUp(self):
        previous = os.umask(0o077)
        self.addCleanup(os.umask, previous)

    def deny(self, receipts, pins):
        with tempfile.TemporaryDirectory() as temp:
            parent = Path(temp).resolve()
            with patch.multiple(eigen, **pins):
                with self.assertRaises((ValueError, OSError)):
                    eigen.materialize_candidate(parent, *receipts)
            self.assertEqual(list(parent.iterdir()), [])

    def test_official_identity_and_root_metadata_exact(self):
        self.assertEqual(eigen.OFFICIAL_URL, "https://gitlab.com/libeigen/eigen.git")
        self.assertEqual(eigen.OFFICIAL_TAG, "refs/tags/3.4.0")
        self.assertEqual(eigen.COMMIT, "3147391d946bb4b6c68edd901f2add6ac1f31f8c")
        self.assertEqual(eigen.ROOT_TREE, "228ffa5204a0035e58a3e57798dcf23eda0134f2")
        self.assertEqual(eigen.ROOT_TREE_SHA256, "9269578db8b3c6db28c08275a8751ec2663e1d14da7819f3449d6d5ddca126b1")
        self.assertEqual(eigen.EIGEN_TREE, "3a87d0dab1c11e5ca0a260a372ad9e2a07759e5d")
        self.assertEqual(eigen.EIGEN_TREE_SHA256, "a607ae0ec933cd553735499331b1b64a27ddf17a879440a2a27e0af1364c9b6e")
        self.assertEqual(len(eigen.COPYING), 7)
        original = eigen.parse_root(OFFICIAL_ROOT)
        self.assertEqual(len(original), 31)
        self.assertEqual(original["Eigen"], (b"40000", eigen.EIGEN_TREE))
        self.assertEqual({name: original[name][1] for name in eigen.COPYING}, eigen.COPYING)

    def test_exact_batch_request_and_synthetic_tree_bytes(self):
        receipts, pins, files, identifiers = fixture()
        with patch.multiple(eigen, **pins):
            self.assertEqual(eigen.batch_input(*receipts[:3]),
                             b"".join(identifiers[name].encode("ascii") + b"\n" for name in sorted(files)))

    def test_synthetic_valid_materializes_exact_headers_licenses_and_empty_file(self):
        receipts, pins, files, _ = fixture()
        with tempfile.TemporaryDirectory() as temp, patch.multiple(eigen, **pins):
            parent = Path(temp).resolve()
            result = eigen.materialize_candidate(parent, *receipts)
            candidate = parent / eigen.CANDIDATE
            self.assertEqual(list(parent.iterdir()), [candidate])
            self.assertEqual({str(p.relative_to(candidate)) for p in candidate.rglob("*") if p.is_file()}, set(files))
            for name, value in files.items():
                self.assertEqual((candidate / name).read_bytes(), value)
            expected = hashlib.sha256()
            for name, value in sorted(files.items()):
                expected.update((name + "\t" + str(len(value)) + "\t" +
                                 hashlib.sha256(value).hexdigest() + "\n").encode("ascii"))
            self.assertEqual(result, dict(files=len(files), bytes=sum(map(len, files.values())),
                                         sha256=expected.hexdigest(), tree=pins["EIGEN_TREE"],
                                         license_files=7, candidate_only=True))
            self.assertEqual((candidate / "Eigen/src/Core/zero").read_bytes(), b"")

    def test_official_executable_header_metadata_exact(self):
        self.assertEqual(eigen.EXECUTABLE_HEADER_OBJECTS, {
            "Eigen/src/Core/Assign_MKL.h": "c6140d185ba07aabfc930cb76f0834ce6231a710",
            "Eigen/src/Core/arch/AltiVec/PacketMath.h": "2a440545b20c79fbce327a4083f25274d03d553a",
            "Eigen/src/Core/arch/SSE/PacketMath.h": "db102c73a2376887332d2b25f6894bfa86284653",
            "Eigen/src/Core/arch/ZVector/PacketMath.h": "1f55a90a5cd83da1a5c2e90e9da4ff3ff6246757",
            "Eigen/src/Core/util/BlasUtil.h": "e16a564980726ca200dcaf51e15adc72f89876d5",
            "Eigen/src/Core/util/DisableStupidWarnings.h": "fe0cfec0bc2461ac44abca8f3d05b468d3c60fd9",
            "Eigen/src/Core/util/MKL_support.h": "17963fad4d42c979c928b053b45fcb3b099b30f0",
            "Eigen/src/Core/util/Meta.h": "81ae2a32d1d290e3173fb27ed9088a41fcf685de",
            "Eigen/src/misc/lapacke.h": "3d8e24f5a2ea640658a65f70f21f656c40185fea",
        })

    def test_known_header_executable_metadata_materializes_nonexecutable(self):
        receipts, pins, files, _ = fixture(executable_header=True)
        with tempfile.TemporaryDirectory() as temp, patch.multiple(eigen, **pins):
            parent = Path(temp).resolve()
            result = eigen.materialize_candidate(parent, *receipts)
            name = "Eigen/src/Core/Assign_MKL.h"
            header = parent / eigen.CANDIDATE / name
            self.assertEqual(header.read_bytes(), files[name])
            self.assertEqual(header.stat().st_mode & 0o777, 0o600)
            self.assertEqual(result["tree"], pins["EIGEN_TREE"])
            self.assertEqual(result["files"], len(files))

    def test_known_header_wrong_oid_or_mode_and_unlisted_exec_denied(self):
        receipts, pins, _, identifiers = fixture(executable_header=True)
        commit, root, listing, batch = receipts
        name = "Eigen/src/Core/Assign_MKL.h"
        expected = identifiers[name].encode("ascii")
        self.deny((commit, root, listing.replace(expected, b"0"*40), batch), pins)
        self.deny((commit, root, listing.replace(b"100755 blob " + expected,
                                                b"100644 blob " + expected), batch), pins)
        self.deny((commit, root, listing, batch), {**pins, "EXECUTABLE_HEADER_OBJECTS": {}})
        self.deny((commit, root, listing, batch), {**pins, "EXECUTABLE_HEADER_OBJECTS": {name: "0"*40}})

    def test_wrong_commit_or_tree_before_any_mutation(self):
        receipts, pins, _, _ = fixture()
        commit, root, listing, batch = receipts
        self.deny((commit + b"x", root, listing, batch), pins)
        self.deny((commit, root + b"x", listing, batch), pins)
        wrong = commit.replace(pins["ROOT_TREE"].encode("ascii"), b"1"*40)
        self.deny((wrong, root, listing, batch), {**pins, "COMMIT": oid("commit", wrong)})

    def test_root_license_mismatch_even_when_root_hash_recomputed(self):
        receipts, pins, _, _ = fixture()
        commit, root, listing, batch = receipts
        altered = root.replace(bytes.fromhex(pins["COPYING"]["COPYING.MPL2"]), bytes.fromhex("1"*40))
        new_tree = oid("tree", altered)
        new_commit = commit.replace(pins["ROOT_TREE"].encode("ascii"), new_tree.encode("ascii"))
        new_pins = {**pins, "COMMIT": oid("commit", new_commit), "ROOT_TREE": new_tree,
                    "ROOT_TREE_SHA256": hashlib.sha256(altered).hexdigest()}
        self.deny((new_commit, altered, listing, batch), new_pins)

    def test_missing_header_license_or_changed_blob_oid_denies_tree(self):
        receipts, pins, _, identifiers = fixture()
        commit, root, listing, batch = receipts
        for missing in (b"\tEigen/Dense", b"\tCOPYING.MPL2"):
            altered = b"\0".join(row for row in listing.split(b"\0") if not row.endswith(missing))
            self.deny((commit, root, altered, batch), pins)
        altered = listing.replace(identifiers["Eigen/Dense"].encode("ascii"), b"1"*40)
        self.deny((commit, root, altered, batch), pins)

    def test_unsafe_paths_mode_duplicates_and_bad_listing_grammar(self):
        receipts, pins, _, _ = fixture()
        commit, root, listing, batch = receipts
        for replacement in (b"../escape", b"/Eigen/Dense", b"Eigen//Dense", b"Eigen/../escape",
                            b"Other/Dense", b"Eigen\\Dense"):
            self.deny((commit, root, listing.replace(b"Eigen/Dense", replacement), batch), pins)
        self.deny((commit, root, listing.replace(b"100644 blob", b"120000 blob", 1), batch), pins)
        self.deny((commit, root, listing.replace(b"100644 blob", b"100755 blob", 1), batch), pins)
        self.deny((commit, root, listing + listing.split(b"\0")[0] + b"\0", batch), pins)
        self.deny((commit, root, listing[:-1], batch), pins)
        self.deny((commit, root, b"\0".join(reversed(listing[:-1].split(b"\0"))) + b"\0", batch), pins)
        self.deny((commit, root, listing.replace(b"       0\t", b"      00\t"), batch), pins)

    def test_batch_header_type_size_truncation_content_and_extra_rejected(self):
        receipts, pins, _, _ = fixture()
        commit, root, listing, batch = receipts
        row = batch.split(b"\n", 1)[0]
        size = row.split(b" ")[-1]
        bad_header = row[:-len(size)] + b"999999"
        for invalid in (batch.replace(b" blob ", b" tree ", 1), bad_header + batch[len(row):],
                        batch[:-1], batch + b"x", batch.replace(b"synthetic header", b"synthetic headeR", 1)):
            self.deny((commit, root, listing, invalid), pins)

    def test_wrong_version_rejected_even_for_self_consistent_synthetic_tree(self):
        receipts, pins, _, _ = fixture(bad_version=True)
        self.deny(receipts, pins)

    def test_existing_candidate_never_overwritten(self):
        receipts, pins, _, _ = fixture()
        with tempfile.TemporaryDirectory() as temp, patch.multiple(eigen, **pins):
            parent = Path(temp).resolve()
            candidate = parent / eigen.CANDIDATE
            candidate.mkdir()
            (candidate / "keep").write_bytes(b"old")
            with self.assertRaises(FileExistsError):
                eigen.materialize_candidate(parent, *receipts)
            self.assertEqual(list(candidate.iterdir()), [candidate / "keep"])
            self.assertEqual((candidate / "keep").read_bytes(), b"old")

    def test_symlink_candidate_and_linked_parent_preserve_external_objects(self):
        receipts, pins, _, _ = fixture()
        with tempfile.TemporaryDirectory() as temp, patch.multiple(eigen, **pins):
            parent = Path(temp).resolve()
            outside = parent / "outside"
            outside.mkdir()
            (outside / "keep").write_bytes(b"old")
            (parent / eigen.CANDIDATE).symlink_to(outside, target_is_directory=True)
            with self.assertRaises(FileExistsError):
                eigen.materialize_candidate(parent, *receipts)
            link = parent / "link"
            link.symlink_to(outside, target_is_directory=True)
            with self.assertRaises(ValueError):
                eigen.materialize_candidate(link, *receipts)
            self.assertEqual(list(outside.iterdir()), [outside / "keep"])
            self.assertEqual((outside / "keep").read_bytes(), b"old")

    def test_racing_unknown_object_retained_and_blocks_candidate(self):
        receipts, pins, _, _ = fixture()
        original = os.mkdir
        with tempfile.TemporaryDirectory() as temp, patch.multiple(eigen, **pins):
            parent = Path(temp).resolve()
            def race(name, mode=0o777, *, dir_fd=None):
                original(name, mode, dir_fd=dir_fd)
                if name == eigen.CANDIDATE:
                    fd = os.open(name, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW, dir_fd=dir_fd)
                    try:
                        out = os.open("foreign", os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600, dir_fd=fd)
                        with os.fdopen(out, "wb") as stream:
                            stream.write(b"preserve")
                    finally:
                        os.close(fd)
            with patch.object(eigen.os, "mkdir", side_effect=race):
                with self.assertRaises(ValueError):
                    eigen.materialize_candidate(parent, *receipts)
            candidate = parent / eigen.CANDIDATE
            self.assertEqual(list(candidate.iterdir()), [candidate / "foreign"])
            self.assertEqual((candidate / "foreign").read_bytes(), b"preserve")
            with self.assertRaises(FileExistsError):
                eigen.materialize_candidate(parent, *receipts)
