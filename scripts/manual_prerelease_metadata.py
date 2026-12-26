#!/usr/bin/env python3
"""Fail-closed manual prerelease verification; never signs, downloads or publishes."""
import argparse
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
MODEL_EXT = re.compile(r"\.(?:ncnn|onnx|tflite|gguf|ggml|safetensors|pt|pth|weights|param|bin)$", re.I)
SIGNATURE_FILE = re.compile(r"^META-INF/[^/]+\.(?:SF|RSA|DSA|EC)$", re.I)
SHA = re.compile(r"[0-9a-f]{40}\Z")


def require(condition, message):
    if not condition:
        raise ValueError(message)


def verify_archive(apk, unsigned=False):
    require(apk.is_file() and not apk.is_symlink(), "Expected ordinary APK file")
    require(0 < apk.stat().st_size <= MAX_APK, "APK size out of bounds")
    with zipfile.ZipFile(apk) as archive:
        seen = set()
        names = set()
        total_uncompressed = 0
        for info in archive.infolist():
            name = info.filename
            stem = name.removesuffix("/")
            p = PurePosixPath(stem)
            require(bool(stem) and not p.is_absolute() and "\\" not in stem
                    and all(part not in ("", ".", "..") for part in stem.split("/")),
                    "Unsafe archive member")
            require(stem.casefold() not in seen, "Duplicate archive member")
            seen.add(stem.casefold())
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
            require("model.ncnn." not in lower and not MODEL_EXT.search(name),
                    "Model-like file in manual APK: " + name)
            if unsigned:
                require(not SIGNATURE_FILE.fullmatch(name), "Signature file in unsigned input")
            if lower.startswith("lib/"):
                require(name.startswith("lib/arm64-v8a/"), "Unexpected native ABI path")
            with archive.open(info) as src:
                require(hashlib.file_digest(src, "sha256").hexdigest() not in KNOWN_MODEL_DIGESTS,
                        "Known legacy model bytes found")
        require("AndroidManifest.xml" in names and "classes.dex" in names,
                "Not a complete Android APK")
        require("lib/arm64-v8a/lib_shelfpulse_native.so" in names,
                "Missing expected native library")
        require(archive.testzip() is None, "Corrupt ZIP member")


def verify_identity(apk, aapt):
    require(identity(aapt, apk, reject_debuggable=True) == (VERSION_CODE, VERSION_NAME),
            "Unexpected manual prerelease version")


def verify_unsigned(apk, aapt, apksigner, zipalign):
    verify_archive(apk, unsigned=True)
    verify_identity(apk, aapt)
    subprocess.run([zipalign, "-c", "-P", "16", "4", str(apk)], check=True)
    result = subprocess.run([apksigner, "verify", "--min-sdk-version", "26", str(apk)],
                            stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    require(result.returncode != 0, "Unsigned input unexpectedly verifies as signed")
    print("MANUAL_PRE_RELEASE_UNSIGNED_VERIFIED", digest(apk), apk.stat().st_size)


def verify_signed(apk, aapt, apksigner, zipalign, source, output):
    require(apk.name == APK_NAME, "Incorrect manual prerelease filename")
    require(SHA.fullmatch(source), "Exact reviewed source SHA required")
    require(output.name == METADATA_NAME, "Never emit stable OTA metadata from manual prerelease")
    verify_archive(apk)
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
