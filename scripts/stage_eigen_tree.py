#!/usr/bin/env python3
"""Pure, dormant Eigen 3.4.0 Git-object receipt verification/materialization.

No network, Git invocation, checkout, archive execution, compiler, product
dependency lookup, or cache admission. A separate qualified driver may supply
bounded receipts from the fixed official Git object acquisition later.
"""
import hashlib
import os
from pathlib import Path
import re
import stat

OFFICIAL_URL = "https://gitlab.com/libeigen/eigen.git"
OFFICIAL_TAG = "refs/tags/3.4.0"
COMMIT = "3147391d946bb4b6c68edd901f2add6ac1f31f8c"
ROOT_TREE = "228ffa5204a0035e58a3e57798dcf23eda0134f2"
ROOT_TREE_SHA256 = "9269578db8b3c6db28c08275a8751ec2663e1d14da7819f3449d6d5ddca126b1"
EIGEN_TREE = "3a87d0dab1c11e5ca0a260a372ad9e2a07759e5d"
EIGEN_TREE_SHA256 = "a607ae0ec933cd553735499331b1b64a27ddf17a879440a2a27e0af1364c9b6e"
COPYING = {
    "COPYING.APACHE": "61e948d2aaa3f7cd1db246b874d3b8ad1e8204fb",
    "COPYING.BSD": "8964ddfdd0effc65e8dd90ea1d8c411efb30e5fd",
    "COPYING.GPL": "94a9ed024d3859793618152ea559a168bbcbb5e2",
    "COPYING.LGPL": "4362b49151d7b34ef83b3067a8f9c9f877d72a0e",
    "COPYING.MINPACK": "132cc3f33fa7fd4169a92b05241db59c8428a7ab",
    "COPYING.MPL2": "14e2f777f6c395e7e04ab4aa306bbcc4b0c1120e",
    "COPYING.README": "de5b6321582327d85c88749388edf2576cd242c8",
}
# Exact upstream Git metadata only; output is always ordinary mode0600.
EXECUTABLE_HEADER_OBJECTS = {
    "Eigen/src/Core/Assign_MKL.h": "c6140d185ba07aabfc930cb76f0834ce6231a710",
    "Eigen/src/Core/arch/AltiVec/PacketMath.h": "2a440545b20c79fbce327a4083f25274d03d553a",
    "Eigen/src/Core/arch/SSE/PacketMath.h": "db102c73a2376887332d2b25f6894bfa86284653",
    "Eigen/src/Core/arch/ZVector/PacketMath.h": "1f55a90a5cd83da1a5c2e90e9da4ff3ff6246757",
    "Eigen/src/Core/util/BlasUtil.h": "e16a564980726ca200dcaf51e15adc72f89876d5",
    "Eigen/src/Core/util/DisableStupidWarnings.h": "fe0cfec0bc2461ac44abca8f3d05b468d3c60fd9",
    "Eigen/src/Core/util/MKL_support.h": "17963fad4d42c979c928b053b45fcb3b099b30f0",
    "Eigen/src/Core/util/Meta.h": "81ae2a32d1d290e3173fb27ed9088a41fcf685de",
    "Eigen/src/misc/lapacke.h": "3d8e24f5a2ea640658a65f70f21f656c40185fea",
}
VERSION_PATH = "Eigen/src/Core/util/Macros.h"
CANDIDATE = "eigen3-3.4.0-verified-candidate"
MAX_COMMIT = 65536
MAX_TREE = 65536
MAX_LISTING = 1024 * 1024
MAX_FILES = 4096
MAX_FILE = 4 * 1024 * 1024
MAX_TOTAL = 32 * 1024 * 1024
MAX_BATCH = MAX_TOTAL + MAX_FILES * 128
COMPONENT = re.compile(r"[A-Za-z0-9_.+-]{1,128}\Z", re.ASCII)
OID = re.compile(r"[0-9a-f]{40}\Z", re.ASCII)
ROW = re.compile(rb"(100644|100755) blob ([0-9a-f]{40}) +(0|[1-9][0-9]{0,9})\t([^\0]+)\Z")


def need(ok):
    if not ok:
        raise ValueError("Eigen fixed tree receipt HOLD")


def git_oid(kind, data):
    need(type(data) is bytes and kind in ("commit", "tree", "blob"))
    return hashlib.sha1((kind + " " + str(len(data)) + "\0").encode("ascii") + data).hexdigest()


def component(name):
    return COMPONENT.fullmatch(name) is not None and name not in (".", "..")


def pack_tree(entries):
    """Git canonical tree order: directories compare as name plus slash."""
    need(all(component(name) and mode in (b"40000", b"100644", b"100755") and OID.fullmatch(oid)
             for name, (mode, oid) in entries.items()))
    names = sorted(entries, key=lambda name: name.encode("ascii") +
                   (b"/" if entries[name][0] == b"40000" else b"\0"))
    need(len({name.lower() for name in names}) == len(names))
    return b"".join(entries[name][0] + b" " + name.encode("ascii") + b"\0" +
                    bytes.fromhex(entries[name][1]) for name in names)


def parse_root(raw):
    need(type(raw) is bytes and 0 < len(raw) <= MAX_TREE)
    need(git_oid("tree", raw) == ROOT_TREE and hashlib.sha256(raw).hexdigest() == ROOT_TREE_SHA256)
    offset = 0
    entries = {}
    while offset < len(raw):
        space = raw.find(b" ", offset)
        end = raw.find(b"\0", space + 1) if space >= 0 else -1
        need(space > offset and end > space + 1 and end + 21 <= len(raw))
        mode = raw[offset:space]
        name = raw[space + 1:end].decode("ascii", errors="strict")
        need(component(name) and name not in entries and mode in (b"40000", b"100644"))
        entries[name] = (mode, raw[end + 1:end + 21].hex())
        offset = end + 21
    need(offset == len(raw) and pack_tree(entries) == raw)
    need(entries.get("Eigen") == (b"40000", EIGEN_TREE))
    need(all(entries.get(name) == (b"100644", oid) for name, oid in COPYING.items()))
    return entries


def check_commit(raw, root):
    need(type(raw) is bytes and 0 < len(raw) <= MAX_COMMIT)
    need(git_oid("commit", raw) == COMMIT)
    header, separator, _ = raw.partition(b"\n\n")
    need(separator == b"\n\n")
    lines = header.split(b"\n")
    need(lines[0] == ("tree " + ROOT_TREE).encode("ascii") and
         sum(line.startswith(b"tree ") for line in lines) == 1)
    parse_root(root)


def parse_listing(raw):
    """Exact NUL-delimited git ls-tree -r -z -l --full-tree selected paths."""
    need(type(raw) is bytes and 0 < len(raw) <= MAX_LISTING and raw.endswith(b"\0"))
    records = raw[:-1].split(b"\0")
    need(0 < len(records) <= MAX_FILES)
    items = []
    seen = set()
    folded = set()
    prefixes = {}
    total = 0
    for record in records:
        match = ROW.fullmatch(record)
        need(match is not None)
        mode = match[1]
        oid = match[2].decode("ascii")
        size = int(match[3])
        path = match[4].decode("ascii", errors="strict")
        expected_mode_oid = EXECUTABLE_HEADER_OBJECTS.get(path)
        if expected_mode_oid is None:
            need(mode == b"100644")
        else:
            need(mode == b"100755" and oid == expected_mode_oid)
        parts = tuple(path.split("/"))
        need(len(path) <= 512 and 0 < len(parts) <= 32 and all(component(p) for p in parts))
        need(path not in seen and path.lower() not in folded and 0 <= size <= MAX_FILE)
        need((len(parts) > 1 and parts[0] == "Eigen") or
             (len(parts) == 1 and COPYING.get(path) == oid))
        for i in range(1, len(parts) + 1):
            actual = parts[:i]
            key = tuple(p.lower() for p in actual)
            need(prefixes.setdefault(key, actual) == actual)
        total += size
        need(total <= MAX_TOTAL)
        seen.add(path)
        folded.add(path.lower())
        items.append((parts, oid, size, mode))
    names = ["/".join(parts) for parts, _, _, _ in items]
    need(names == sorted(names))
    required = set(COPYING) | set(EXECUTABLE_HEADER_OBJECTS) | {"Eigen/Dense", VERSION_PATH}
    need(required.issubset(seen) and all(size>0 for parts, _, size, _ in items if "/".join(parts) in required))
    check_subtree(items)
    return tuple(items)


def check_subtree(items):
    trees = {("Eigen",): {}}
    for parts, oid, _, mode in items:
        if parts[0] != "Eigen":
            continue
        for i in range(1, len(parts) - 1):
            parent = parts[:i]
            name = parts[i]
            entry = trees[parent].get(name)
            need(entry is None or entry[0] == b"40000")
            trees[parent][name] = (b"40000", "0" * 40)
            trees.setdefault(parts[:i + 1], {})
        directory = trees[parts[:-1]]
        need(parts[-1] not in directory)
        directory[parts[-1]] = (mode, oid)
    for path in sorted(trees, key=lambda p: (-len(p), p)):
        raw = pack_tree(trees[path])
        need(len(raw) <= MAX_TREE)
        oid = git_oid("tree", raw)
        if len(path) == 1:
            need(oid == EIGEN_TREE and hashlib.sha256(raw).hexdigest() == EIGEN_TREE_SHA256)
        else:
            trees[path[:-1]][path[-1]] = (b"40000", oid)


def batch_input(commit, root, listing):
    """Exact local cat-file --batch requests, only after official tree proof."""
    check_commit(commit, root)
    items = parse_listing(listing)
    return b"".join(oid.encode("ascii") + b"\n" for _, oid, _, _ in items)


def checked_files(commit, root, listing, batch):
    check_commit(commit, root)
    return _checked_tree_files(listing, batch)


def _checked_tree_files(listing, batch):
    """Internal shared tree/blob receipt checks; caller proves acquisition identity."""
    items = parse_listing(listing)
    need(type(batch) is bytes and 0 < len(batch) <= MAX_BATCH)
    offset = 0
    files = []
    manifest = hashlib.sha256()
    for parts, oid, size, _ in items:
        header = (oid + " blob " + str(size) + "\n").encode("ascii")
        need(batch[offset:offset + len(header)] == header)
        offset += len(header)
        need(offset + size + 1 <= len(batch) and batch[offset + size:offset + size + 1] == b"\n")
        value = batch[offset:offset + size]
        offset += size + 1
        need(git_oid("blob", value) == oid)
        path = "/".join(parts)
        if path == VERSION_PATH:
            for name, version in ((b"WORLD", b"3"), (b"MAJOR", b"4"), (b"MINOR", b"0")):
                rows = re.findall(rb"(?m)^#define[ \t]+EIGEN_" + name +
                                  rb"_VERSION[ \t]+([^\r\n]+)\r?$", value)
                need(rows == [version])
        digest = hashlib.sha256(value).hexdigest()
        manifest.update((path + "\t" + str(size) + "\t" + digest + "\n").encode("ascii"))
        files.append((parts, value))
    need(offset == len(batch))
    return tuple(files), manifest.hexdigest()


def dir_identity(st):
    need(stat.S_ISDIR(st.st_mode) and st.st_uid == os.getuid() and stat.S_IMODE(st.st_mode) == 0o700)
    return (st.st_dev, st.st_ino, st.st_uid, st.st_mode)


def file_identity(st):
    need(stat.S_ISREG(st.st_mode) and st.st_uid == os.getuid() and stat.S_IMODE(st.st_mode) == 0o600
         and st.st_nlink == 1)
    return (st.st_dev, st.st_ino, st.st_uid, st.st_mode, st.st_nlink,
            st.st_size, st.st_mtime_ns, st.st_ctime_ns)


def open_dir(name, parent=None):
    return os.open(name, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW | os.O_CLOEXEC, dir_fd=parent)


def open_known(root, parts, known):
    fd = os.dup(root)
    try:
        need(dir_identity(os.fstat(fd)) == known[()])
        for index, name in enumerate(parts):
            child = open_dir(name, fd)
            try:
                expected = known[parts[:index + 1]]
                need(dir_identity(os.fstat(child)) == expected and
                     dir_identity(os.stat(name, dir_fd=fd, follow_symlinks=False)) == expected)
            except BaseException:
                os.close(child)
                raise
            os.close(fd)
            fd = child
        return fd
    except BaseException:
        os.close(fd)
        raise


def materialize_candidate(parent, commit, root, listing, batch):
    """Create one fresh fixed candidate in an explicitly owned private parent.

    All receipts and bytes are verified before mutation. No retry, replacement,
    recursive deletion, or production promotion. A failed created candidate is
    intentionally retained and future attempts refuse the occupied name.
    """
    files, digest = checked_files(commit, root, listing, batch)
    return _materialize_checked_candidate(parent, files, digest)


def _materialize_checked_candidate(parent, files, digest):
    """Internal writer invoked only after full, acquisition-specific byte proofs."""
    parent = Path(parent)
    need(sys_platform_linux() and parent.is_absolute() and parent.resolve(strict=True) == parent)
    parent_fd = open_dir(parent)
    try:
        parent_id = dir_identity(os.fstat(parent_fd))
        def reprove_parent():
            need(dir_identity(os.fstat(parent_fd)) == parent_id and
                 dir_identity(parent.lstat()) == parent_id)
        reprove_parent()
        os.mkdir(CANDIDATE, mode=0o700, dir_fd=parent_fd)
        candidate_fd = open_dir(CANDIDATE, parent_fd)
        try:
            root_id = dir_identity(os.fstat(candidate_fd))
            need(root_id[0] == parent_id[0] and not os.listdir(candidate_fd))
            known = {(): root_id}
            entries = {(): set()}
            for parts, _ in files:
                for i in range(1, len(parts)):
                    entries.setdefault(parts[:i], set())
                    entries[parts[:i-1]].add(parts[i-1])
                entries[parts[:-1]].add(parts[-1])
            created = {}
            for parts in sorted(entries, key=lambda path: (len(path), path)):
                if not parts:
                    continue
                fd = open_known(candidate_fd, parts[:-1], known)
                try:
                    os.mkdir(parts[-1], mode=0o700, dir_fd=fd)
                    child = open_dir(parts[-1], fd)
                    try:
                        ident = dir_identity(os.fstat(child))
                        need(ident[0] == root_id[0] and
                             dir_identity(os.stat(parts[-1], dir_fd=fd, follow_symlinks=False)) == ident)
                        known[parts] = ident
                    finally:
                        os.close(child)
                finally:
                    os.close(fd)
            for parts, value in files:
                fd = open_known(candidate_fd, parts[:-1], known)
                try:
                    out = os.open(parts[-1], os.O_WRONLY | os.O_CREAT | os.O_EXCL |
                                  os.O_NOFOLLOW | os.O_CLOEXEC, 0o600, dir_fd=fd)
                    with os.fdopen(out, "wb") as stream:
                        need(stream.write(value) == len(value))
                        stream.flush()
                        ident = file_identity(os.fstat(stream.fileno()))
                        need(ident[0] == root_id[0] and ident[5] == len(value) and
                             file_identity(os.stat(parts[-1], dir_fd=fd, follow_symlinks=False)) == ident)
                        created[parts] = ident
                finally:
                    os.close(fd)
            def check_membership():
                for parts, names in entries.items():
                    fd = open_known(candidate_fd, parts, known)
                    try:
                        need(set(os.listdir(fd)) == names)
                    finally:
                        os.close(fd)
            check_membership()
            for parts, expected in files:
                fd = open_known(candidate_fd, parts[:-1], known)
                try:
                    source = os.open(parts[-1], os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK |
                                     os.O_CLOEXEC, dir_fd=fd)
                    with os.fdopen(source, "rb") as stream:
                        need(file_identity(os.fstat(stream.fileno())) == created[parts])
                        need(stream.read(len(expected) + 1) == expected)
                        need(file_identity(os.fstat(stream.fileno())) == created[parts] and
                             file_identity(os.stat(parts[-1], dir_fd=fd, follow_symlinks=False)) == created[parts])
                finally:
                    os.close(fd)
            check_membership()
            reprove_parent()
            need(dir_identity(os.fstat(candidate_fd)) == root_id and
                 dir_identity(os.stat(CANDIDATE, dir_fd=parent_fd, follow_symlinks=False)) == root_id)
            return {"files": len(files), "bytes": sum(len(value) for _, value in files),
                    "sha256": digest, "tree": EIGEN_TREE, "license_files": len(COPYING),
                    "candidate_only": True}
        finally:
            os.close(candidate_fd)
    finally:
        os.close(parent_fd)


def sys_platform_linux():
    # Explicitly limited to the already qualified Linux dirfd semantics.
    import sys
    return sys.platform == "linux"
