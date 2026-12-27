#!/usr/bin/env python3
"""Fail-closed manual prerelease verification; never signs, downloads or publishes."""
import argparse
import collections
import hashlib
import json
from pathlib import Path, PurePosixPath
import re
import stat
import subprocess
import zipfile

from ota_release_metadata import APP, REPO, PERSISTENT_SIGNER, MAX_APK, MODEL_SHA256
from ota_release_metadata import identity, signer, digest

TAG = "v2.5.0-manual-rc1"
VERSION_NAME = "2.5.0"
VERSION_CODE = 14
APK_NAME = "ShelfPulse-Manual-2.5.0-arm64-v8a.apk"
METADATA_NAME = "manual-release.json"  # Intentionally not the stable OTA release.json.
MODE = "manual-photo-audit-no-model"
PERMITTED_ASSET_FILES = {"assets/dexopt/baseline.prof", "assets/dexopt/baseline.profm"}
KNOWN_MODEL_DIGESTS = set(MODEL_SHA256.values())
# Exact Java class resource from official kotlinx-coroutines-core-jvm 1.9.0 (Maven):
# JAR SHA-256 ad89c2892235e670f222d819cb3d81188143cb19a05b59df9889ae4269f5c70a.
PINNED_NONMODEL_BIN = {"DebugProbesKt.bin": (1728, "4d13bd92f86a0b1415062b8ed57655c0738ccfbdf0786c1d730d988b27fd4400")}
# Exact case-distinct AAPT2 resource groups observed in unsigned run 51994615848.
# APK member paths are inspected, not extracted to a case-insensitive filesystem.
PINNED_RESOURCE_COLLISIONS = {
    frozenset(("res/9N.9.png", "res/9n.9.png")),
    frozenset(("res/Gt.9.png", "res/gt.9.png")),
    frozenset(("res/QZ.xml", "res/qz.xml")),
    frozenset(("res/X3.9.png", "res/x3.9.png")),
    frozenset(("res/YG.9.png", "res/yg.9.png")),
}
MODEL_EXT = re.compile(r"\.(?:ncnn|onnx|tflite|gguf|ggml|safetensors|pt|pth|weights|param|bin)$", re.I)
SIGNATURE_FILE = re.compile(r"^META-INF/[^/]+\.(?:SF|RSA|DSA|EC)$", re.I)
APK_SIGNING_BLOCK_MAGIC = b"APK Sig Block 42"
# Android 15 apksig (used by the pinned Build Tools 35.0.0 workflow):
# ApkSignerTool prints its final verdict and V1SchemeVerifier reports a missing
# JAR manifest for this unsigned APK. No generic nonzero status is sufficient.
# https://android.googlesource.com/platform/tools/apksig/+/refs/tags/android-15.0.0_r1/
UNSIGNED_APKSIGNER_STDERR = b"DOES NOT VERIFY\nERROR: Missing META-INF/MANIFEST.MF\n"
SHA = re.compile(r"[0-9a-f]{40}\Z")


def require(condition, message):
    if not condition:
        raise ValueError(message)


def verify_archive(apk, unsigned=False):
    require(apk.is_file() and not apk.is_symlink(), "Expected ordinary APK file")
    require(0 < apk.stat().st_size <= MAX_APK, "APK size out of bounds")
    with zipfile.ZipFile(apk) as archive:
        if unsigned:
            # Android v2/v3 signatures live outside ZIP members, immediately
            # before the central directory. Reject even a malformed signing
            # block with this footer; do not rely on a v1 absence report alone.
            require(archive.start_dir >= len(APK_SIGNING_BLOCK_MAGIC), "Invalid central directory")
            with apk.open("rb") as src:
                src.seek(archive.start_dir - len(APK_SIGNING_BLOCK_MAGIC))
                require(src.read(len(APK_SIGNING_BLOCK_MAGIC)) != APK_SIGNING_BLOCK_MAGIC,
                        "APK signing block in unsigned input")
        seen = set()
        groups = collections.defaultdict(list)
        names = set()
        total_uncompressed = 0
        for info in archive.infolist():
            name = info.filename
            stem = name.removesuffix("/")
            p = PurePosixPath(stem)
            require(bool(stem) and not p.is_absolute() and "\\" not in stem
                    and all(part not in ("", ".", "..") for part in stem.split("/")),
                    "Unsafe archive member")
            require(stem not in seen, "Exact duplicate or directory/file conflict: " + name)
            seen.add(stem)
            groups[stem.casefold()].append(info)
            names.add(name)
            require(not info.flag_bits & 1 and not stat.S_ISLNK(info.external_attr >> 16),
                    "Encrypted or symlink APK member")
            require(not name.casefold().startswith("assets/models/"), "Model asset directory found")
            if info.is_dir():
                continue
            total_uncompressed += info.file_size
            require(total_uncompressed <= MAX_APK * 3, "Uncompressed APK size exceeds bound")
            lower = name.casefold()
            require(not lower.startswith("assets/") or name in PERMITTED_ASSET_FILES,
                    "Unexpected bundled asset: " + name)
            require("model.ncnn." not in lower, "Model-like file in manual APK: " + name)
            pinned = PINNED_NONMODEL_BIN.get(name)
            if MODEL_EXT.search(name):
                require(pinned is not None, "Model-like file in manual APK: " + name)
                require(info.file_size == pinned[0], "Pinned dependency member size mismatch")
            if unsigned:
                require(not SIGNATURE_FILE.fullmatch(name), "Signature file in unsigned input")
            if lower.startswith("lib/"):
                require(name.startswith("lib/arm64-v8a/"), "Unexpected native ABI path")
            with archive.open(info) as src:
                member_sha = hashlib.file_digest(src, "sha256").hexdigest()
                require(member_sha not in KNOWN_MODEL_DIGESTS, "Known legacy model bytes found")
                if pinned is not None:
                    require(member_sha == pinned[1], "Pinned dependency member hash mismatch")
        require("AndroidManifest.xml" in names and "classes.dex" in names,
                "Not a complete Android APK")
        require("lib/arm64-v8a/lib_shelfpulse_native.so" in names,
                "Missing expected native library")
        require(archive.testzip() is None, "Corrupt ZIP member")
        collision_paths = set()
        for members in groups.values():
            if len(members) == 1:
                continue
            pair = frozenset(info.filename for info in members)
            require(len(members) == 2 and pair in PINNED_RESOURCE_COLLISIONS
                    and all(not info.is_dir() for info in members),
                    "Unreviewed casefold collision: " + repr(sorted(pair)))
            for info in members:
                with archive.open(info) as src:
                    prefix = src.read(8)
                if info.filename.endswith(".png"):
                    require(prefix == b"\x89PNG\r\n\x1a\n", "Pinned PNG resource magic mismatch")
                else:
                    require(prefix[:4] == b"\x03\x00\x08\x00", "Pinned binary XML resource magic mismatch")
                collision_paths.add(info.filename)
        return collision_paths


def verify_collision_resources(apk, aapt, collision_paths):
    if not collision_paths:
        return
    aapt2 = str(Path(aapt).with_name("aapt2"))
    lines = subprocess.run([aapt2, "dump", "resources", str(apk)], check=True,
                           text=True, stdout=subprocess.PIPE).stdout.splitlines()
    for name in sorted(collision_paths):
        kind = "PNG" if name.endswith(".png") else "XML"
        pattern = re.compile(r"\(file\)\s+" + re.escape(name) + r"\s+type=" + kind + r"\s*$")
        require(sum(pattern.search(line) is not None for line in lines) == 1,
                "Pinned resource must have exactly one matching AAPT2 reference: " + name)
    print("MANUAL_PRE_RELEASE_PINNED_RESOURCE_REFERENCES_VERIFIED", len(collision_paths))


def verify_identity(apk, aapt):
    require(identity(aapt, apk, reject_debuggable=True) == (VERSION_CODE, VERSION_NAME),
            "Unexpected manual prerelease version")


def verify_unsigned(apk, aapt, apksigner, zipalign):
    collision_paths = verify_archive(apk, unsigned=True)
    verify_collision_resources(apk, aapt, collision_paths)
    verify_identity(apk, aapt)
    subprocess.run([zipalign, "-c", "-P", "16", "4", str(apk)], check=True)
    result = subprocess.run([apksigner, "verify", "--min-sdk-version", "26", str(apk)],
                            stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    if result.returncode == 0:
        raise ValueError("Unsigned input unexpectedly verifies as signed")
    # Only the exact known unsigned verdict from the pinned Android verifier
    # is accepted. JVM failures, signals, malformed signatures, warnings and
    # extra/ambiguous output must fail closed, even when exit status is 1.
    if (result.returncode != 1 or result.stdout != b""
            or result.stderr != UNSIGNED_APKSIGNER_STDERR):
        def diagnostic(data):
            # Escape control characters and bound output on CI; never turn
            # arbitrary diagnostic text into a new workflow command.
            return repr(data[:2048]) + (" [truncated]" if len(data) > 2048 else "")
        raise ValueError(
            f"apksigner did not conclusively report an unsigned APK (exit {result.returncode}; "
            f"stdout={diagnostic(result.stdout)}; stderr={diagnostic(result.stderr)})"
        )
    print("MANUAL_PRE_RELEASE_UNSIGNED_VERIFIED", digest(apk), apk.stat().st_size)


def verify_signed(apk, aapt, apksigner, zipalign, source, output):
    require(apk.name == APK_NAME, "Incorrect manual prerelease filename")
    require(SHA.fullmatch(source), "Exact reviewed source SHA required")
    require(output.name == METADATA_NAME, "Never emit stable OTA metadata from manual prerelease")
    collision_paths = verify_archive(apk)
    verify_collision_resources(apk, aapt, collision_paths)
    verify_identity(apk, aapt)
    subprocess.run([zipalign, "-c", "-P", "16", "4", str(apk)], check=True)
    actual, debug = signer(apksigner, apk)
    require(actual == PERSISTENT_SIGNER and not debug, "Persistent signer mismatch")
    payload = dict(schemaVersion=1, applicationId=APP, distributionMode=MODE,
                   channel="manual-prerelease", tag=TAG, sourceCommit=source,
                   apkFilename=APK_NAME, versionCode=VERSION_CODE, versionName=VERSION_NAME,
                   apkUrl=f"https://github.com/{REPO}/releases/download/{TAG}/{APK_NAME}",
                   sha256=digest(apk), sizeBytes=apk.stat().st_size,
                   signerSha256=actual, automaticUpdate=False,
                   identityMigrationFrom="v2.4.0", modelAssetsIncluded=False)
    body = (json.dumps(payload, ensure_ascii=False, sort_keys=True, separators=(",", ":")) + "\n").encode()
    require(len(body) <= 16384, "Manual metadata exceeds bound")
    with output.open("xb") as sink:
        sink.write(body)
    print("MANUAL_PRE_RELEASE_SIGNED_VERIFIED", payload["sha256"], payload["sizeBytes"])


def main():
    if not __debug__:
        raise RuntimeError("Do not disable the existing Android identity assertions")
    parser = argparse.ArgumentParser(description=__doc__)
    modes = parser.add_mutually_exclusive_group(required=True)
    modes.add_argument("--unsigned", type=Path)
    modes.add_argument("--candidate", type=Path)
    parser.add_argument("--aapt", required=True)
    parser.add_argument("--apksigner", required=True)
    parser.add_argument("--zipalign", required=True)
    parser.add_argument("--source")
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    if args.unsigned:
        require(args.source is None and args.output is None, "Unsigned proof cannot issue metadata")
        verify_unsigned(args.unsigned, args.aapt, args.apksigner, args.zipalign)
    else:
        require(args.source and args.output, "Signed proof requires source and output")
        verify_signed(args.candidate, args.aapt, args.apksigner, args.zipalign, args.source, args.output)


if __name__ == "__main__":
    main()
