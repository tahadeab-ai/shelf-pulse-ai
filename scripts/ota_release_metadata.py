#!/usr/bin/env python3
"""Verify the immutable existing release and a signed OTA candidate. Never publishes."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import zipfile

if not __debug__:
    raise RuntimeError("Do not disable release verification assertions")

APP = "com.shelfpulse.ai"
REPO = "tahadeab-ai/shelf-pulse-ai"
APK = "ShelfPulse-AI-arm64-v8a.apk"
LEGACY_SHA = "082d7f740c645f6e1b8e04b88f1a724273cf5153f10b42c702a784eac7d93d20"
LEGACY_SIGNER = "4c5e86453cc34fc7c921d7041c254546ca8bdfe825dc57b60e06b7608cf9e938"
PERSISTENT_SIGNER = "70f97c9b4bfbde30c0b77cc584f4f05d7607db07c1541013002a142ef73d3039"
MAX_APK = 134217728
# Existing, reviewed models-v1.1.0 release pair (CI 51848233402).
MODEL_SHA256 = {
    "model.ncnn.param": "de23d8459a0e0b280b33a2ff4e68758f8daa3563960f355cdf6a362908ab53d1",
    "model.ncnn.bin": "18e0f8d1fc7e4835796ad6c0c38da990adf109c6bd5f7b9f75a41012da9ad394",
}
SEMVER = re.compile(r"(0|[1-9][0-9]{0,8})(\.(0|[1-9][0-9]{0,8})){2}\Z")
SHA = re.compile(r"[0-9a-f]{64}\Z")

def run(*cmd):
    return subprocess.run(cmd, check=True, text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE).stdout

def digest(path):
    assert 0 < path.stat().st_size <= MAX_APK
    with path.open("rb") as src:
        return hashlib.file_digest(src, "sha256").hexdigest()

def verify_model_directory(directory):
    for name, expected in MODEL_SHA256.items():
        path = directory / name
        assert path.is_file() and not path.is_symlink(), f"Missing or invalid model asset: {name}"
        assert digest(path) == expected, f"Model asset hash mismatch: {name}"


def verify_model_apk(apk):
    with zipfile.ZipFile(apk) as archive:
        for name, expected in MODEL_SHA256.items():
            member = f"assets/models/{name}"
            entries = [entry for entry in archive.infolist() if entry.filename == member]
            assert len(entries) == 1, f"Expected exactly one APK model asset: {name}"
            info = entries[0]
            assert 0 < info.file_size <= MAX_APK and not info.is_dir(), f"Invalid APK model asset: {name}"
            with archive.open(info) as src:
                assert hashlib.file_digest(src, "sha256").hexdigest() == expected, f"APK model hash mismatch: {name}"


def signer(apksigner, path):
    result = run(apksigner, "verify", "--min-sdk-version", "26", "--print-certs", str(path))
    fingerprints = re.findall(r"(?m)^Signer #\d+ certificate SHA-256 digest: ([0-9a-fA-F]{64})\s*$", result)
    assert len(fingerprints) == 1, "APK must have exactly one signer"
    return fingerprints[0].lower(), bool(re.search(r"(?mi)^Signer #1 certificate DN:.*(?:CN=Android Debug|CN=AndroidDebug)", result))

def identity(aapt, path, reject_debuggable=False):
    result = run(aapt, "dump", "badging", str(path))
    if reject_debuggable:
        assert not re.search(r"(?m)^application-debuggable\s*$", result), "Debuggable candidate rejected"
    m = re.search(r"(?m)^package: name='([^']+)' versionCode='([0-9]+)' versionName='([^']+)'", result)
    assert m and m[1] == APP and SEMVER.fullmatch(m[3]), "Unexpected application identity"
    assert re.search(r"(?m)^native-code: 'arm64-v8a'\s*$", result), "Expected arm64-only APK"
    assert re.search(r"(?m)^sdkVersion:'26'\s*$", result), "Unexpected minimum Android SDK"
    assert re.search(r"(?m)^targetSdkVersion:'35'\s*$", result), "Unexpected target Android SDK"
    code = int(m[2])
    assert 0 < code <= 2147483647, "Unsupported Android version code"
    return code, m[3]

def baseline(args):
    assert SHA.fullmatch(args.previous_sha) and digest(args.previous) == args.previous_sha, "Published baseline bytes mismatch"
    actual, debug = signer(args.apksigner, args.previous)
    code, name = identity(args.aapt, args.previous)
    assert args.previous_tag == "v" + name, "Published baseline tag/version mismatch"
    if args.identity_migration:
        assert (args.previous_tag, code, name) == ("v2.4.0", 13, "2.4.0"), "One-time migration is only from v2.4.0"
        assert args.previous_sha == LEGACY_SHA and actual == LEGACY_SIGNER and debug, "Immutable legacy identity evidence mismatch"
    else:
        assert actual == PERSISTENT_SIGNER and not debug, "Expected existing persistent signer; no fallback migration"
    return code

def main():
    if sys.argv[1:2] == ["--verify-model-directory"]:
        p = argparse.ArgumentParser()
        p.add_argument("--verify-model-directory", type=Path, required=True)
        verify_model_directory(p.parse_args().verify_model_directory)
        return
    p = argparse.ArgumentParser()
    p.add_argument("--previous", type=Path, required=True)
    p.add_argument("--previous-tag", required=True)
    p.add_argument("--previous-sha", required=True)
    p.add_argument("--identity-migration", action="store_true")
    p.add_argument("--apksigner", required=True)
    p.add_argument("--aapt", required=True)
    p.add_argument("--candidate", type=Path)
    p.add_argument("--unsigned", type=Path)
    p.add_argument("--output", type=Path)
    args = p.parse_args()
    old_version = baseline(args)
    if args.unsigned:
        code, _ = identity(args.aapt, args.unsigned, reject_debuggable=True)
        assert code > old_version, "OTA version must increase"
        assert digest(args.unsigned)
        verify_model_apk(args.unsigned)
    if args.candidate:
        assert args.output and args.candidate.name == APK
        verify_model_apk(args.candidate)
        current, debug = signer(args.apksigner, args.candidate)
        assert current == PERSISTENT_SIGNER and not debug, "Candidate must use the approved persistent certificate"
        code, name = identity(args.aapt, args.candidate, reject_debuggable=True)
        assert code > old_version, "OTA version must increase"
        notes = os.environ["OTA_CHANGELOG"]
        if args.identity_migration:
            notes += ("\nOne-time signing migration: not an in-place update from v2.4.0. "
                      "Uninstalling deletes private app data. Save and verify external reports first; "
                      "full old inventory restore is unavailable.\n"
                      "ترحيل توقيع لمرة واحدة: ليس تحديثاً مباشراً من الإصدار 2.4.0. "
                      "حذف التطبيق يمحو بياناته الخاصة. احفظ التقارير خارج التطبيق وتحقق منها أولاً؛ "
                      "استعادة المخزون القديم بالكامل غير متاحة.")
        assert 0 < len(notes.encode("utf-16-le")) // 2 <= 2000 and notes.strip()
        assert not any((ord(c) < 32 and c not in "\r\n\t") or 0x7f <= ord(c) <= 0x9f
                       or 0x202a <= ord(c) <= 0x202e or 0x2066 <= ord(c) <= 0x2069 for c in notes)
        tag = "v" + name
        payload = dict(schemaVersion=1, applicationId=APP, tag=tag, apkFilename=APK,
                       versionCode=code, versionName=name,
                       apkUrl=f"https://github.com/{REPO}/releases/download/{tag}/{APK}",
                       sha256=digest(args.candidate), sizeBytes=args.candidate.stat().st_size,
                       signerSha256=current, changelog=notes)
        body = json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        assert len(body) <= 16384
        with args.output.open("xb") as out:
            out.write(body)
        print(f"Verified OTA candidate identity, versionCode={code}, sha256={payload['sha256']}")
    else:
        print(f"Verified published baseline; first identity migration={args.identity_migration}; no signing performed")

if __name__ == "__main__":
    main()
