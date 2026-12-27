# Local NCNN pair integrity preparation (not a runnable import)

ShelfPulse's published manual-only prerelease remains unchanged. The manual build excludes bundled model assets and deliberately never loads or calls the NCNN JNI engine. The ordinary weighted development profile is not eligible for distribution; existing model redistribution rights and replacement accuracy are still unverified. No real model files, weights, known model digests, or approved model profiles are included by this foundation.

## Scope

`NcnnPairIntegrityVerifier` is an isolated, pure Kotlin preparation contract for a future caller that explicitly supplies two local streams and a manifest. It checks the declared byte counts and SHA-256 of each file, stages them in a unique private disposable directory, and independently reads the staged bytes back. A successful result is **verified-bytes only**. It does not parse NCNN layers, inspect or qualify architecture, establish rights, prove accuracy, load JNI, enable AI, create a runnable model import, or alter any active model. There is no UI/SAF entry point, automatic download, model registry, or production activation path.

A caller must establish its own authorization to use the selected files. Matching a caller's supplied digest confirms integrity against that declaration, not that the declaration is trustworthy or that the files may be used or distributed.

## Manifest schema v1

The manifest is intentionally limited to a flat strict ASCII JSON object, with these exact six fields, in any order:

| Key | Value |
| --- | --- |
| `schemaVersion` | Integer literal `1` |
| `candidateProfileId` | Exact declaration `shelfpulse-ncnn-pair-integrity-unqualified-v1` |
| `paramSizeBytes` | Integer literal 1 through 1,048,576 |
| `paramSha256` | Exactly 64 lowercase hexadecimal characters |
| `binSizeBytes` | Integer literal 1 through 33,554,432 |
| `binSha256` | Exactly 64 lowercase hexadecimal characters |

The profile identifier is an **unqualified integrity declaration**, not an approved runtime topology or an allowlisted weight pair. No topology or model digest allowlist is populated. The input accepts JSON whitespace and unescaped ASCII tokens; duplicate/unknown/missing fields, paths, escaped strings, noncanonical integers, numeric coercion, trailing content and manifests over 16 KiB are rejected. A bounded stream entry point reads at most 16 KiB plus one byte and closes the input. The parsed value is validated again by its typed constructor.

## Local staging and limits

- The future caller must supply an existing canonical, exclusively controlled application-private staging root (for example a dedicated subdirectory of `noBackupFilesDir`, never FileProvider exports or an active model directory). The verifier creates a unique child using fixed generated leaf names; the manifest cannot determine paths.
- Parameter and binary files have conservative independent caps of 1 MiB and 32 MiB, respectively. The initial free-space check requires their exact aggregate declared bytes, a manifest allowance and 32 MiB extra space. Streams are opened only as needed, closed on every outcome, read in at most 64 KiB chunks and checked for exact length including an extra-byte test. Short, long, failed or zero-progress reads and incorrect hashes fail closed.
- Files use exclusive creation, forced writes, then independent no-follow regular-file size/hash read-back of both candidates and the exact canonical staged manifest receipt. No pre-existing pair is replaced. Staging has no durable publication pointer, no activation operation, and no claim of crash-safe promotion.
- The returned owner must be closed after use. Its first close attempt permanently revokes all handle access, even if cleanup fails. If cleanup is refused or only partially completes, close may be retried on the same owner without reopening it. Previously obtained paths are not revocable filesystem capabilities; callers must stop using them before disposal. Failure/cancellation removes only the exact generated regular leaves and operation directory; an unexpected entry, symbolic link or indeterminate existence/cleanup failure is retained/reported instead of recursively deleting unknown files. No automatic orphan reaper or restart recovery is implemented by this foundation. The future caller must own that lifecycle before exposing selection to users.
- Cancellation is checked between bounded I/O calls. It cannot interrupt an arbitrary provider that blocks inside a read/open call; any future caller must arrange provider-specific timeout/cancellation. File-size caps do not cap native parser allocations. Never use this verifier as permission to load an untrusted NCNN graph.

## What must be established before a future runnable import

A separate reviewed no-bundled-weights import-capable build would require a rights-cleared, versioned topology/decoder profile and independently reviewed exact model artifact identity, resource limits on graph operators/shapes/weights, and isolated CPU qualification with finite-output/accuracy and timeout/memory checks before any JNI activation. The current manual-only guard must not be weakened. Candidate staging and native activation must be distinct; retain prior valid state until a new model is verified and preserve model/tracker epoch ownership, manual inventory and backup behavior. The existing packaged-assets extraction fallback is not an importer or safe rollback mechanism. No such profile or activation is provided here.

Deterministic JVM tests use small synthetic byte arrays only: strict schema/digest/size rejection, bounded manifest reads and input closure, short/long/incorrect streams, partial second-stream failure, cooperative cancellation, independent staged-byte and canonical receipt tamper read-back, unique directory ownership, rejection of symlink roots/leaves, permanent handle revocation after successful or failed close, and safe cleanup retry without removing unknown leaves. They demonstrate integrity mechanics, not NCNN compatibility or device inference.
