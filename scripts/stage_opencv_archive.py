#!/usr/bin/env python3
"""Dormant, fresh-only OpenCV Mobile v34 qualification helper for Linux.

No legacy cache, other dependencies, build, or release admission.
Reuse the exact previously qualified NCNN archive primitives without changing
their source, globals, or invoking their network/staging entry points.
"""
import hashlib
import os
from pathlib import Path
import re
import stat
import subprocess
import sys
import types
import zipfile

OPENCV_TAG = "v34"
OPENCV_UPSTREAM_COMMIT = "ba8975050b76ced3ff62c497575cf8145b8fc39c"
OPENCV_URL = "https://github.com/nihui/opencv-mobile/releases/download/v34/opencv-mobile-4.12.0-android.zip"
OPENCV_SIZE = 19_462_316
OPENCV_SHA256 = "d2561021f763ec45b81ebf20681460f9bbcde5c97ac0af9a367c1e3c82caf56a"
OPENCV_PREFIX = "opencv-mobile-4.12.0-android"
STAGE_NAME = ".opencv-mobile-v34-stage"
FINAL_NAME = "opencv-mobile-android"
ARCHIVE_NAME = "archive.zip"
MAX_FILE = 256 * 1024 * 1024
MAX_TOTAL = 512 * 1024 * 1024
ABIS = ("armeabi-v7a", "arm64-v8a", "x86", "x86_64")
COMMON_BYTES = 14421
COMMON_SHA256 = "67c296e8aafe51023003aad790ad12bcf60aaf12d0a7f565e9922bb978507fd8"


def need(condition):
    if not condition:
        raise ValueError("OpenCV fresh archive admission HOLD")


def load_common():
    """Execute only exact bounded, authenticated source bytes, never a lookup
    from cwd, PYTHONPATH, a downloaded archive, or a caller-selected module.
    """
    script = Path(__file__).absolute()
    need(script.resolve(strict=True) == script)
    path = script.parent / "stage_ncnn_archive.py"
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK | os.O_CLOEXEC)
    try:
        before = os.fstat(fd)
        need(stat.S_ISREG(before.st_mode) and before.st_uid == os.getuid() and
             before.st_nlink == 1 and stat.S_IMODE(before.st_mode) & 0o022 == 0 and
             before.st_size == COMMON_BYTES)
        with os.fdopen(os.dup(fd), "rb") as source:
            data = source.read(COMMON_BYTES + 1)
        def identity(st):
            return (st.st_dev, st.st_ino, st.st_uid, st.st_mode, st.st_nlink,
                    st.st_size, st.st_mtime_ns, st.st_ctime_ns)
        need(len(data) == COMMON_BYTES and hashlib.sha256(data).hexdigest() == COMMON_SHA256 and
             identity(os.fstat(fd)) == identity(before) and
             identity(path.lstat()) == identity(before))
    finally:
        os.close(fd)
    module = types.ModuleType("shelfpulse_verified_archive_primitives")
    exec(compile(data, "stage_ncnn_archive.py", "exec"), module.__dict__)
    return module


def download_fixed(stream):
    import resource

    def limit_child_file_size():
        resource.setrlimit(resource.RLIMIT_FSIZE, (OPENCV_SIZE, OPENCV_SIZE))

    subprocess.run(
        ["/usr/bin/curl", "--disable", "--fail", "--silent", "--show-error",
         "--location", "--proto", "=https", "--proto-redir", "=https",
         "--max-redirs", "5", "--connect-timeout", "15", "--max-time", "180",
         "--max-filesize", str(OPENCV_SIZE), "--url", OPENCV_URL],
        stdin=subprocess.DEVNULL, stdout=stream, stderr=subprocess.DEVNULL,
        timeout=190, check=True, preexec_fn=limit_child_file_size,
    )
    stream.flush()


def required_file(common, root_fd, parts, limit, *, small=False):
    """Fixed SDK layout path, held dirfds, static bounded data only."""
    device = os.fstat(root_fd).st_dev
    held = []
    edges = []
    try:
        parent = root_fd
        for component in parts[:-1]:
            fd = common.open_dir(component, dir_fd=parent)
            held.append(fd)
            st = common.plain_owned_dir(fd)
            need(st.st_dev == device and stat.S_IMODE(st.st_mode) == 0o700)
            edges.append((parent, component, fd, st))
            parent = fd
        fd = os.open(parts[-1], os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK | os.O_CLOEXEC,
                     dir_fd=parent)
        try:
            st = os.fstat(fd)
            need(stat.S_ISREG(st.st_mode) and st.st_dev == device and st.st_uid == os.getuid() and
                 st.st_nlink == 1 and stat.S_IMODE(st.st_mode) == 0o600 and 0 < st.st_size <= MAX_FILE)
            with os.fdopen(os.dup(fd), "rb") as reader:
                data = reader.read(limit + 1 if small else limit)
            need(len(data) == (st.st_size if small else min(limit, st.st_size)) and
                 (not small or st.st_size <= limit))
            need(common.identity(os.fstat(fd)) == common.identity(st) and
                 common.identity(os.stat(parts[-1], dir_fd=parent, follow_symlinks=False)) == common.identity(st))
            for parent_fd, component, edge_fd, expected in edges:
                need(common.same_dir(os.fstat(edge_fd), expected) and
                     common.same_dir(os.stat(component, dir_fd=parent_fd, follow_symlinks=False), expected))
            return data
        finally:
            os.close(fd)
    finally:
        for fd in reversed(held):
            os.close(fd)


def validate_layout(common, root_fd):
    """Required static layout only. Never parse CMake as executable or load ELF."""
    jni = ("sdk", "native", "jni")
    static = ("sdk", "native", "staticlibs")
    header = jni + ("include", "opencv2")
    required_file(common, root_fd, jni + ("OpenCVConfig.cmake",), 1)
    required_file(common, root_fd, header + ("core.hpp",), 1)
    required_file(common, root_fd, header + ("imgproc.hpp",), 1)
    version = required_file(common, root_fd, header + ("core", "version.hpp"), 8192, small=True)
    for name, expected in ((b"MAJOR", b"4"), (b"MINOR", b"12"), (b"REVISION", b"0")):
        rows = re.findall(rb"(?m)^#define[ \t]+CV_VERSION_" + name + rb"[ \t]+([^\r\n]+)\r?$", version)
        need(rows == [expected])
    held = []
    edges = []
    try:
        parent = root_fd
        device = os.fstat(root_fd).st_dev
        for component in static:
            fd = common.open_dir(component, dir_fd=parent)
            held.append(fd)
            st = common.plain_owned_dir(fd)
            need(st.st_dev == device and stat.S_IMODE(st.st_mode) == 0o700)
            edges.append((parent, component, fd, st))
            parent = fd
        need(set(os.listdir(parent)) == set(ABIS))
        for parent_fd, component, fd, expected in edges:
            need(common.same_dir(os.fstat(fd), expected) and
                 common.same_dir(os.stat(component, dir_fd=parent_fd, follow_symlinks=False), expected))
    finally:
        for fd in reversed(held):
            os.close(fd)
    for abi in ABIS:
        config = required_file(common, root_fd, jni + ("abi-" + abi, "OpenCVConfig.cmake"), 65536, small=True)
        rows = re.findall(rb'(?m)^set\(OpenCV_ANDROID_NATIVE_API_LEVEL[ \t]+\"([0-9]+)\"\)[ \t]*\r?$', config)
        need(rows == [b"21"])
        for name in ("libopencv_core.a", "libopencv_imgproc.a"):
            need(required_file(common, root_fd, static + (abi, name), 8) == b"!<arch>\n")


def install_fresh_at(common, target_dir, parent_fd, reprove):
    """Fresh OpenCV v34 only, using the caller's retained authenticated directory."""
    if reprove is not None:
        reprove()
    parent_stat = os.fstat(parent_fd)
    need(stat.S_ISDIR(parent_stat.st_mode) and parent_stat.st_uid == os.getuid() and
         stat.S_IMODE(parent_stat.st_mode) & 0o022 == 0)
    need(common.absent_at(parent_fd, FINAL_NAME) and common.absent_at(parent_fd, STAGE_NAME))
    os.mkdir(STAGE_NAME, mode=0o700, dir_fd=parent_fd)
    stage_fd = common.open_dir(STAGE_NAME, dir_fd=parent_fd)
    try:
        stage_stat = os.fstat(stage_fd)
        need(stage_stat.st_uid == os.getuid() and stat.S_IMODE(stage_stat.st_mode) == 0o700)
        need(stage_stat.st_dev == parent_stat.st_dev and not os.listdir(stage_fd) and
             common.absent_at(parent_fd, FINAL_NAME))
        archive_fd = os.open(ARCHIVE_NAME, os.O_CREAT | os.O_EXCL | os.O_RDWR | os.O_NOFOLLOW,
                             0o600, dir_fd=stage_fd)
        with os.fdopen(archive_fd, "w+b") as stream:
            if reprove is not None:
                reprove()
            download_fixed(stream)
            before = os.fstat(stream.fileno())
            need(stat.S_ISREG(before.st_mode) and before.st_uid == os.getuid() and
                 before.st_nlink == 1 and before.st_size == OPENCV_SIZE)
            # Anchor path-based exclusive Python ZIP output to the retained
            # Linux directory descriptor, not a later lookup of its name.
            stage_path = Path("/proc/self/fd") / str(stage_fd)
            anchored = stage_path.stat()
            need((anchored.st_dev, anchored.st_ino) == (stage_stat.st_dev, stage_stat.st_ino))
            common.extract_verified(stream, stage_path, OPENCV_SIZE, OPENCV_SHA256, OPENCV_PREFIX,
                                    max_entries=8192, max_file=MAX_FILE, max_total=MAX_TOTAL)
            need(common.identity(os.fstat(stream.fileno())) == common.identity(before))
            need(common.identity(os.stat(ARCHIVE_NAME, dir_fd=stage_fd, follow_symlinks=False)) == common.identity(before))
            root = os.stat(OPENCV_PREFIX, dir_fd=stage_fd, follow_symlinks=False)
            need(stat.S_ISDIR(root.st_mode) and root.st_dev == stage_stat.st_dev)
            root_fd = common.open_dir(OPENCV_PREFIX, dir_fd=stage_fd)
            try:
                need(common.same_dir(os.fstat(root_fd), root))
                validate_layout(common, root_fd)
                need(common.same_dir(os.fstat(root_fd), root) and
                     common.same_dir(os.stat(OPENCV_PREFIX, dir_fd=stage_fd, follow_symlinks=False), root))
            finally:
                os.close(root_fd)
            parent_current = os.stat(target_dir, follow_symlinks=False)
            need(stat.S_ISDIR(parent_current.st_mode) and
                 (parent_current.st_dev, parent_current.st_ino) == (parent_stat.st_dev, parent_stat.st_ino))
            current = os.stat(STAGE_NAME, dir_fd=parent_fd, follow_symlinks=False)
            need((current.st_dev, current.st_ino) == (stage_stat.st_dev, stage_stat.st_ino))
            need(set(os.listdir(stage_fd)) == {ARCHIVE_NAME, OPENCV_PREFIX})
            if reprove is not None:
                reprove()
            common.no_replace_move(stage_fd, OPENCV_PREFIX, parent_fd, FINAL_NAME)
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
            need(common.identity(os.stat(ARCHIVE_NAME, dir_fd=stage_fd, follow_symlinks=False)) == common.identity(before))
            os.unlink(ARCHIVE_NAME, dir_fd=stage_fd)
        need(not os.listdir(stage_fd))
        current = os.stat(STAGE_NAME, dir_fd=parent_fd, follow_symlinks=False)
        need((current.st_dev, current.st_ino) == (stage_stat.st_dev, stage_stat.st_ino))
        os.rmdir(STAGE_NAME, dir_fd=parent_fd)
    finally:
        os.close(stage_fd)



def install_project_fresh(project_root):
    """Walk existing checkout directories without following links or creating ancestors."""
    common = load_common()
    need(sys.platform == "linux" and project_root.is_absolute() and
         project_root.resolve(strict=True) == project_root)
    held = []
    edges = []
    try:
        root_fd = common.open_dir(project_root)
        held.append(root_fd)
        root_stat = common.plain_owned_dir(root_fd)

        def reprove():
            need(common.same_dir(os.stat(project_root, follow_symlinks=False), root_stat))
            for parent_fd, name, child_fd, expected in edges:
                need(common.same_dir(os.fstat(child_fd), expected))
                need(common.same_dir(os.stat(name, dir_fd=parent_fd, follow_symlinks=False), expected))

        current_fd = root_fd
        for name in ("app", "src", "main", "cpp"):
            child = common.open_dir(name, dir_fd=current_fd)
            held.append(child)
            info = common.plain_owned_dir(child)
            edges.append((current_fd, name, child, info))
            current_fd = child
        # All four tracked directories must already exist. A plain canonical
        # CMakeLists is an additional checkout anchor, not a content signature.
        anchor = os.stat("CMakeLists.txt", dir_fd=current_fd, follow_symlinks=False)
        need(stat.S_ISREG(anchor.st_mode) and anchor.st_uid == os.getuid())
        reprove()
        if common.absent_at(current_fd, "third_party"):
            # Only this fixed leaf is allowed to be newly created. If another
            # party races creation, mkdir fails rather than claiming it.
            os.mkdir("third_party", mode=0o700, dir_fd=current_fd)
        target_fd = common.open_dir("third_party", dir_fd=current_fd)
        held.append(target_fd)
        info = common.plain_owned_dir(target_fd)
        edges.append((current_fd, "third_party", target_fd, info))
        reprove()
        target_dir = project_root / "app/src/main/cpp/third_party"
        need(target_dir.resolve(strict=True) == target_dir)
        install_fresh_at(common, target_dir, target_fd, reprove)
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
        print("OPENCV_V34_FRESH_ARCHIVE_HOLD (existing/staged inputs retained; no cache verification)", file=sys.stderr)
        return 1
    print("OPENCV_V34_FRESH_SHA256_SIZE_STATIC_LAYOUT_PASS (candidate only; release HOLD)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
