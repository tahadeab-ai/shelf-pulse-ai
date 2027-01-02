#!/usr/bin/env python3
"""Dormant one-archive adapter for the exact independently pinned Eigen tree.

Archive names, modes and commit comment are not Git object authentication.
The selected contents must reconstruct the separately pinned canonical
path/mode/blob-ID inventory and Eigen tree. No raw commit object is available
from this acquisition method. No network, extraction, Git or execution here.
"""
import hashlib
import io
import stat
import struct
import zipfile

from scripts import stage_eigen_tree as eigen

ARCHIVE_URL = (
    "https://gitlab.com/api/v4/projects/libeigen%2Feigen/repository/archive.zip"
    "?sha=3147391d946bb4b6c68edd901f2add6ac1f31f8c&include_lfs_blobs=false"
)
MAX_ARCHIVE = 16 * 1024 * 1024
MAX_MEMBERS = 8192
EXPECTED_FILES = 344
EXPECTED_DIRS = 48
EXPECTED_METADATA_BYTES = 30201
EXPECTED_METADATA_SHA256 = "fb8eb045785452783aba950df9aa053c8e657b98f44c52733c01a47f942b0bc2"


def checked_archive(raw):
    """Check immutable bounded ZIP bytes before any filesystem mutation."""
    need = eigen.need
    need(type(raw) is bytes and 0 < len(raw) <= MAX_ARCHIVE)
    # Preflight classic single-disk EOCD before ZipFile allocates metadata.
    # The official Git ZIP comment is exactly the 40-byte commit label.
    end = len(raw) - 22 - 40
    need(end >= 4 and raw[:4] == b"PK\x03\x04")
    (signature, disk, central_disk, disk_count, count, central_size,
     central_offset, comment_size) = struct.unpack_from("<4s4H2LH", raw, end)
    need(signature == b"PK\x05\x06" and disk == central_disk == 0 and
         0 < count == disk_count <= MAX_MEMBERS and comment_size == 40 and
         0 < central_offset < end and 0 < central_size <= MAX_ARCHIVE and
         central_offset + central_size == end)
    # Verify central framing/count independently before metadata allocation;
    # reject hidden extra rows or truncated variable-length fields.
    cursor = central_offset
    for _ in range(count):
        need(cursor + 46 <= end and raw[cursor:cursor + 4] == b"PK\x01\x02")
        name_size, extra_size, entry_comment = struct.unpack_from("<3H", raw, cursor + 28)
        need(0 < name_size <= 4096 and extra_size <= 4096 and entry_comment <= 4096)
        cursor += 46 + name_size + extra_size + entry_comment
        need(cursor <= end)
    need(cursor == end)
    with zipfile.ZipFile(io.BytesIO(raw), "r") as archive:
        # Git archive emits this comment for commit-ish ZIPs. It is a
        # consistency check only, not an authenticated raw commit object.
        need(archive.comment == eigen.COMMIT.encode("ascii"))
        members = archive.infolist()
        need(len(members) == count)
        offsets = [item.header_offset for item in members]
        need(len(set(offsets)) == count and min(offsets) == 0 and max(offsets) < central_offset)
        root = None
        seen = set()
        folded = set()
        files = {}
        dirs = set()
        total = 0
        for item in members:
            name = item.filename
            need(name == item.orig_filename and 0 < len(name) <= 1024 and
                 "\\" not in name and "\0" not in name and not name.startswith("/") and
                 all(ord(character) >= 32 and ord(character) != 127 for character in name))
            is_dir = item.is_dir()
            components = tuple((name[:-1] if is_dir else name).split("/"))
            need(0 < len(components) <= 33 and
                 all(part and part not in (".", "..") and ":" not in part for part in components))
            if root is None:
                root = components[0]
                need(eigen.component(root) and root.startswith("eigen-"))
            need(components[0] == root and components not in seen)
            seen.add(components)
            mode = (item.external_attr >> 16) & 0xffff
            file_type = stat.S_IFMT(mode)
            need(file_type in ((0, stat.S_IFDIR) if is_dir else (0, stat.S_IFREG)) and
                 (is_dir or not (item.external_attr & 0x10)))
            if len(components) == 1:
                need(is_dir)
                continue
            parts = components[1:]
            head = parts[0]
            relevant = head.lower() == "eigen" or head.lower().startswith("copying.")
            if not relevant:
                # No decompression or materialization of unselected content.
                continue
            need((head == "Eigen" or head in eigen.COPYING) and
                 all(eigen.component(part) for part in parts))
            path = "/".join(parts)
            need(len(path) <= 512 and path.lower() not in folded)
            folded.add(path.lower())
            need(item.compress_type in (zipfile.ZIP_STORED, zipfile.ZIP_DEFLATED) and
                 item.flag_bits & ~0x80e == 0 and
                 0 <= item.compress_size <= MAX_ARCHIVE)
            if is_dir:
                need(head == "Eigen" and item.file_size == 0 and
                     item.compress_size == 0)
                dirs.add(parts)
                continue
            need((head == "Eigen" and len(parts) > 1 or
                  head in eigen.COPYING and len(parts) == 1) and
                 0 <= item.file_size <= eigen.MAX_FILE)
            need(len(files) < EXPECTED_FILES)
            total += item.file_size
            need(total <= eigen.MAX_TOTAL)
            with archive.open(item, "r") as source:
                value = source.read(item.file_size + 1)
                need(len(value) == item.file_size and source.read(1) == b"")
            oid = eigen.git_oid("blob", value)
            # Authentic Git mode comes from fixed independently observed
            # metadata, never from the archive filesystem permission field.
            git_mode = "100755" if path in eigen.EXECUTABLE_HEADER_OBJECTS else "100644"
            files[path] = (git_mode, oid, value)
        need((root,) in seen and len(files) == EXPECTED_FILES)
        expected_dirs = {tuple(path.split("/")[:index]) for path in files
                         for index in range(1, len(path.split("/")))}
        need(dirs == expected_dirs and len(dirs) == EXPECTED_DIRS)
        rows = sorted(files.items())
        metadata = b"".join((mode + " blob " + oid + "\t" + path + "\0").encode("ascii")
                            for path, (mode, oid, _) in rows)
        need(len(metadata) == EXPECTED_METADATA_BYTES and
             hashlib.sha256(metadata).hexdigest() == EXPECTED_METADATA_SHA256)
        listing = b"".join((mode + " blob " + oid + " " + str(len(value)) + "\t" + path + "\0").encode("ascii")
                           for path, (mode, oid, value) in rows)
        batch = b"".join((oid + " blob " + str(len(value)) + "\n").encode("ascii") + value + b"\n"
                         for _, (_, oid, value) in rows)
        # Full canonical subtree, license OIDs, known modes, each body,
        # exact version macros and manifest digest checked by existing core.
        return eigen._checked_tree_files(listing, batch)


def materialize_archive_candidate(parent, raw):
    """Archive-specific proof first; only the existing fixed private writer."""
    files, digest = checked_archive(raw)
    return eigen._materialize_checked_candidate(parent, files, digest)
