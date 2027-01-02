#!/usr/bin/env python3
"""Authenticate and stage only the fresh NCNN 20261020 Linux build input.

Not a cache, existing-tree, other dependency, or release integrity verifier.
The CLI exclusively reserves its own fixed private staging directory.
"""
import ctypes
import hashlib
import hmac
import os
from pathlib import Path
import re
import stat
import subprocess
import sys
import zipfile

NCNN_URL = "https://github.com/Tencent/ncnn/releases/download/20261020/ncnn-20261020-android-vulkan.zip"
NCNN_SIZE = 40_701_701
NCNN_SHA256 = "6e0c5f9b397faf32b923de2ef6210af9bf375851869dceff06a8005331981086"
NCNN_PREFIX = "ncnn-20261020-android-vulkan"
STAGE_NAME = ".ncnn-20261020-stage"
FINAL_NAME = "ncnn-android-vulkan"
ARCHIVE_NAME = "archive.zip"
MAX_ENTRIES = 8192
MAX_FILE = 512 * 1024 * 1024
MAX_TOTAL = 1024 * 1024 * 1024
CHUNK = 64 * 1024
COMPONENT = re.compile(r"[A-Za-z0-9_.+-]{1,128}\Z", re.ASCII)


class Hold(ValueError):
    """Fail-closed admission; never print untrusted names or contents."""


def need(condition):
    if not condition:
        raise Hold("NCNN archive admission HOLD")


def identity(st):
    return (st.st_dev, st.st_ino, st.st_size, st.st_mtime_ns, st.st_ctime_ns)


def authenticate(stream, expected_size, expected_sha256):
    """Read the same already-open regular archive, never a second pathname."""
    need(type(expected_size) is int and 0 < expected_size <= NCNN_SIZE)
    need(re.fullmatch(r"[0-9a-f]{64}", expected_sha256) is not None)
    stream.seek(0)
    digest = hashlib.sha256()
    count = 0
    while True:
        block = stream.read(CHUNK)
        if not block:
            break
        count += len(block)
        need(count <= expected_size)
        digest.update(block)
    need(count == expected_size and hmac.compare_digest(digest.hexdigest(), expected_sha256))
    stream.seek(0)


def inventory(archive, prefix, max_entries=MAX_ENTRIES, max_file=MAX_FILE, max_total=MAX_TOTAL):
    """Preflight the entire central directory before making any output files."""
    infos = archive.infolist()
    need(0 < len(infos) <= max_entries)
    entries = {}
    directories = {tuple([prefix])}
    folded = {}
    total = 0
    files = []
    for info in infos:
        name = info.filename
        need(info.orig_filename == name and len(name) <= 512 and "\x00" not in name)
        directory = info.is_dir()
        raw = name[:-1] if directory else name
        parts = tuple(raw.split("/"))
        need(bool(parts) and parts[0] == prefix and len(parts) <= 24)
        need(all(COMPONENT.fullmatch(p) is not None and p not in (".", "..") for p in parts))
        need(parts not in entries and (len(parts) > 1 or directory))
        need(info.flag_bits & 1 == 0 and info.compress_type in (zipfile.ZIP_STORED, zipfile.ZIP_DEFLATED))
        # Accept normal ZIPs that omit the POSIX type, but never a declared
        # symbolic link, device, socket, FIFO, or directory/file discrepancy.
        mode_type = stat.S_IFMT(info.external_attr >> 16)
        need(mode_type in (0, stat.S_IFDIR if directory else stat.S_IFREG))
        need(not (info.external_attr & 0x10) or directory)
        need(0 <= info.file_size <= max_file and 0 <= info.compress_size <= NCNN_SIZE)
        need(not directory or info.file_size == 0)
        for i in range(1, len(parts) + 1):
            actual = parts[:i]
            key = tuple(p.lower() for p in actual)
            prior = folded.setdefault(key, actual)
            need(prior == actual and len(folded) <= MAX_ENTRIES * 4)
        entries[parts] = directory
        directories.update(parts[:i] for i in range(1, len(parts)))
        if directory:
            directories.add(parts)
        else:
            total += info.file_size
            need(total <= max_total)
            files.append((parts, info))
    need(bool(files) and not any(parts in directories for parts, _ in files))
    return sorted(directories, key=lambda parts: (len(parts), parts)), files


def extract_verified(stream, private_stage, expected_size, expected_sha256, prefix,
                     max_entries=MAX_ENTRIES, max_file=MAX_FILE, max_total=MAX_TOTAL):
    """Synthetic tests may supply a fixture identity; CLI never accepts one."""
    authenticate(stream, expected_size, expected_sha256)
    with zipfile.ZipFile(stream, "r") as archive:
        directories, files = inventory(archive, prefix, max_entries, max_file, max_total)
        # Every directory is created once in the exclusive private stage.
        # No extractall, no archive-controlled mode or links, no overwrites.
        for parts in directories:
            private_stage.joinpath(*parts).mkdir(mode=0o700)
        for parts, info in files:
            count = 0
            with archive.open(info, "r") as source, private_stage.joinpath(*parts).open("xb") as output:
                while True:
                    block = source.read(CHUNK)
                    if not block:
                        break
                    count += len(block)
                    need(count <= info.file_size)
                    need(output.write(block) == len(block))
                need(count == info.file_size)
    authenticate(stream, expected_size, expected_sha256)


def no_replace_move(source_dir_fd, source_name, destination_dir_fd, destination_name):
    """Linux atomic no-replace rename. No check-then-rename or fallback."""
    need(sys.platform == "linux")
    libc = ctypes.CDLL(None, use_errno=True)
    rename = getattr(libc, "renameat2", None)
    need(rename is not None)
    rename.argtypes = (ctypes.c_int, ctypes.c_char_p, ctypes.c_int, ctypes.c_char_p, ctypes.c_uint)
    rename.restype = ctypes.c_int
    need(rename(source_dir_fd, os.fsencode(source_name), destination_dir_fd,
                os.fsencode(destination_name), 1) == 0)  # RENAME_NOREPLACE


def open_dir(path, *, dir_fd=None):
    return os.open(path, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW, dir_fd=dir_fd)


def absent_at(dir_fd, name):
    try:
        os.stat(name, dir_fd=dir_fd, follow_symlinks=False)
    except FileNotFoundError:
        return True
    return False


def download_fixed(stream):
    """Exact public URL, bounded transfer to the newly created private file."""
    import resource

    def limit_child_file_size():
        # Single-threaded Linux CLI only; the child cannot grow the output
        # past the official byte size even if a server omits Content-Length.
        resource.setrlimit(resource.RLIMIT_FSIZE, (NCNN_SIZE, NCNN_SIZE))

    subprocess.run(
        ["/usr/bin/curl", "--disable", "--fail", "--silent", "--show-error",
         "--location", "--proto", "=https", "--proto-redir", "=https",
         "--max-redirs", "5", "--connect-timeout", "15", "--max-time", "180",
         "--max-filesize", str(NCNN_SIZE), "--url", NCNN_URL],
        stdin=subprocess.DEVNULL, stdout=stream, stderr=subprocess.DEVNULL,
        timeout=190, check=True, preexec_fn=limit_child_file_size,
    )
    stream.flush()


def plain_owned_dir(fd):
    info = os.fstat(fd)
    need(stat.S_ISDIR(info.st_mode) and info.st_uid == os.getuid() and
         stat.S_IMODE(info.st_mode) & 0o022 == 0)
    return info


def same_dir(info, expected):
    return (stat.S_ISDIR(info.st_mode) and info.st_uid == os.getuid() and
            stat.S_IMODE(info.st_mode) & 0o022 == 0 and
            (info.st_dev, info.st_ino) == (expected.st_dev, expected.st_ino))


def install_fresh_at(target_dir, parent_fd, reprove=None):
    """Fresh NCNN only, using the caller's retained authenticated directory."""
    if reprove is not None:
        reprove()
    parent_stat = os.fstat(parent_fd)
    need(stat.S_ISDIR(parent_stat.st_mode) and parent_stat.st_uid == os.getuid() and
         stat.S_IMODE(parent_stat.st_mode) & 0o022 == 0)
    need(absent_at(parent_fd, FINAL_NAME) and absent_at(parent_fd, STAGE_NAME))
    os.mkdir(STAGE_NAME, mode=0o700, dir_fd=parent_fd)
    stage_fd = open_dir(STAGE_NAME, dir_fd=parent_fd)
    try:
        stage_stat = os.fstat(stage_fd)
        need(stage_stat.st_uid == os.getuid() and stat.S_IMODE(stage_stat.st_mode) == 0o700)
        need(stage_stat.st_dev == parent_stat.st_dev and not os.listdir(stage_fd) and
             absent_at(parent_fd, FINAL_NAME))
        archive_fd = os.open(ARCHIVE_NAME, os.O_CREAT | os.O_EXCL | os.O_RDWR | os.O_NOFOLLOW,
                             0o600, dir_fd=stage_fd)
        with os.fdopen(archive_fd, "w+b") as stream:
            if reprove is not None:
                reprove()
            download_fixed(stream)
            before = os.fstat(stream.fileno())
            need(stat.S_ISREG(before.st_mode) and before.st_uid == os.getuid() and
                 before.st_nlink == 1 and before.st_size == NCNN_SIZE)
            # Anchor path-based exclusive Python ZIP output to the retained
            # Linux directory descriptor, not a later lookup of its name.
            stage_path = Path("/proc/self/fd") / str(stage_fd)
            anchored = stage_path.stat()
            need((anchored.st_dev, anchored.st_ino) == (stage_stat.st_dev, stage_stat.st_ino))
            extract_verified(stream, stage_path, NCNN_SIZE, NCNN_SHA256, NCNN_PREFIX)
            need(identity(os.fstat(stream.fileno())) == identity(before))
            need(identity(os.stat(ARCHIVE_NAME, dir_fd=stage_fd, follow_symlinks=False)) == identity(before))
            root = os.stat(NCNN_PREFIX, dir_fd=stage_fd, follow_symlinks=False)
            need(stat.S_ISDIR(root.st_mode) and root.st_dev == stage_stat.st_dev)
            parent_current = os.stat(target_dir, follow_symlinks=False)
            need(stat.S_ISDIR(parent_current.st_mode) and
                 (parent_current.st_dev, parent_current.st_ino) == (parent_stat.st_dev, parent_stat.st_ino))
            current = os.stat(STAGE_NAME, dir_fd=parent_fd, follow_symlinks=False)
            need((current.st_dev, current.st_ino) == (stage_stat.st_dev, stage_stat.st_ino))
            need(set(os.listdir(stage_fd)) == {ARCHIVE_NAME, NCNN_PREFIX})
            if reprove is not None:
                reprove()
            no_replace_move(stage_fd, NCNN_PREFIX, parent_fd, FINAL_NAME)
            moved = os.stat(FINAL_NAME, dir_fd=parent_fd, follow_symlinks=False)
            need(stat.S_ISDIR(moved.st_mode) and (moved.st_dev, moved.st_ino) == (root.st_dev, root.st_ino))
            parent_current = os.stat(target_dir, follow_symlinks=False)
            need(stat.S_ISDIR(parent_current.st_mode) and
                 (parent_current.st_dev, parent_current.st_ino) == (parent_stat.st_dev, parent_stat.st_ino))
            need(set(os.listdir(stage_fd)) == {ARCHIVE_NAME})
            if reprove is not None:
                reprove()
            # Known original archive only. No recursive cleanup and no
            # deletion at all on earlier failures or destination collision.
            need(identity(os.stat(ARCHIVE_NAME, dir_fd=stage_fd, follow_symlinks=False)) == identity(before))
            os.unlink(ARCHIVE_NAME, dir_fd=stage_fd)
        need(not os.listdir(stage_fd))
        current = os.stat(STAGE_NAME, dir_fd=parent_fd, follow_symlinks=False)
        need((current.st_dev, current.st_ino) == (stage_stat.st_dev, stage_stat.st_ino))
        os.rmdir(STAGE_NAME, dir_fd=parent_fd)
    finally:
        os.close(stage_fd)



def install_fresh(target_dir):
    """Existing-directory synthetic/test seam; CLI uses the project hierarchy."""
    need(sys.platform == "linux" and target_dir.resolve(strict=True) == target_dir)
    parent_fd = open_dir(target_dir)
    try:
        plain_owned_dir(parent_fd)
        install_fresh_at(target_dir, parent_fd)
    finally:
        os.close(parent_fd)


def install_project_fresh(project_root):
    """Walk existing checkout directories without following links or creating ancestors."""
    need(sys.platform == "linux" and project_root.is_absolute() and
         project_root.resolve(strict=True) == project_root)
    held = []
    edges = []
    try:
        root_fd = open_dir(project_root)
        held.append(root_fd)
        root_stat = plain_owned_dir(root_fd)

        def reprove():
            need(same_dir(os.stat(project_root, follow_symlinks=False), root_stat))
            for parent_fd, name, child_fd, expected in edges:
                need(same_dir(os.fstat(child_fd), expected))
                need(same_dir(os.stat(name, dir_fd=parent_fd, follow_symlinks=False), expected))

        current_fd = root_fd
        for name in ("app", "src", "main", "cpp"):
            child = open_dir(name, dir_fd=current_fd)
            held.append(child)
            info = plain_owned_dir(child)
            edges.append((current_fd, name, child, info))
            current_fd = child
        # All four tracked directories must already exist. A plain canonical
        # CMakeLists is an additional checkout anchor, not a content signature.
        anchor = os.stat("CMakeLists.txt", dir_fd=current_fd, follow_symlinks=False)
        need(stat.S_ISREG(anchor.st_mode) and anchor.st_uid == os.getuid())
        reprove()
        if absent_at(current_fd, "third_party"):
            # Only this fixed leaf is allowed to be newly created. If another
            # party races creation, mkdir fails rather than claiming it.
            os.mkdir("third_party", mode=0o700, dir_fd=current_fd)
        target_fd = open_dir("third_party", dir_fd=current_fd)
        held.append(target_fd)
        info = plain_owned_dir(target_fd)
        edges.append((current_fd, "third_party", target_fd, info))
        reprove()
        target_dir = project_root / "app/src/main/cpp/third_party"
        need(target_dir.resolve(strict=True) == target_dir)
        install_fresh_at(target_dir, target_fd, reprove)
        reprove()
    finally:
        for fd in reversed(held):
            os.close(fd)


def main():
    try:
        need(len(sys.argv) == 1)
        os.umask(0o077)
        script = Path(__file__).absolute()
        need(script.resolve(strict=True) == script)
        install_project_fresh(script.parent.parent)
    except (OSError, ValueError, RuntimeError, zipfile.BadZipFile, NotImplementedError, subprocess.SubprocessError):
        print("NCNN_FRESH_ARCHIVE_HOLD (existing/staged inputs retained; no cache verification)", file=sys.stderr)
        return 1
    print("NCNN_FRESH_ARCHIVE_SHA256_SIZE_SAFE_STAGING_PASS (fresh input only)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
