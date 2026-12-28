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

A separate reviewed no-bundled-weights import-capable build would require a rights-cleared, versioned topology/decoder profile and independently reviewed exact model artifact identity, resource limits on graph operators/shapes/weights, and isolated CPU qualification with finite-output/accuracy and timeout/memory checks before any JNI activation. The current manual-only guard must not be weakened. Candidate staging and native activation must be distinct; retain prior valid state until a new model is verified and preserve model/tracker epoch ownership, manual inventory and backup behavior. The separate bundled-assets extraction cache described below is not an importer or arbitrary local rollback mechanism. No such profile or activation is provided here.

Deterministic JVM tests use small synthetic byte arrays only: strict schema/digest/size rejection, bounded manifest reads and input closure, short/long/incorrect streams, partial second-stream failure, cooperative cancellation, independent staged-byte and canonical receipt tamper read-back, unique directory ownership, rejection of symlink roots/leaves, permanent handle revocation after successful or failed close, and safe cleanup retry without removing unknown leaves. They demonstrate integrity mechanics, not NCNN compatibility or device inference.

## Preserve legacy local model files during updates

The manual-only build does not invoke the bundled extractor or access model files, even if the extractor is called directly. A normal in-place update with the same package/signing certificate retains application data; never uninstall or clear data to recover a model. The historical v2.4.0 debug signer is incompatible with the persistent release signer, and uninstalling that installation cannot preserve its app-private models or inventory. Save irreplaceable data independently before a migration and observe the existing release guidance.

The weighted development startup no longer reads, deletes, moves, or overwrites the historical `filesDir/models` pair, even on an APK version change or Retry. It requires both actual APK model assets and a valid positive APK version; absent, incomplete, empty or invalid assets fail closed rather than silently loading a legacy pair. This intentionally retires the unqualified automatic local-file fallback. No new local-import or rights-qualified runtime profile is enabled.

The extractor fingerprints both APK streams using a 1 MiB parameter and 32 MiB binary cap before touching the dedicated private `packaged_ncnn_v1` namespace. Pair slots are content-addressed by both SHA-256 digests; exact unchanged bundles are reused across APK version changes only after independent regular-file size/digest read-back. New extraction takes a non-reentrant in-process admission flag and a nonblocking exclusive file lock in that namespace. A cooperating concurrent preparation fails retryably rather than waiting; the lock is not a security boundary against another actor with write access to the app-private directory.

New bytes are copied into a unique UUID staging directory only after writing and forcing a bounded policy-versioned ownership receipt binding the exact stage name and both APK digests. The bytes are checked against the original fingerprints, forced, independently verified, moved with the receipt as a complete same-parent directory without requesting replacement, and verified again. A valid residual receipt in the promoted final slot may be reused after independently verifying both current APK digests; preexisting final slots are never modified. This is a process-interruption recovery design, not a claim of power-loss-durable directory publication or native-model compatibility. A subsequent startup always rechecks the current APK bundle.

With complete bundled assets and the exclusive cooperative lock, the extractor enumerates at most 256 namespace entries before cleanup. It reclaims only canonical stage directories with exact valid ownership receipts revalidated immediately before deletion and only their fixed ordinary parameter, binary and receipt leaves. Large bytes are removed before the receipt. Unknown, markerless, malformed, symlinked, or unexpected entries are retained; suspicious cleanup or scan failures are retryable, not a reason to recursively delete. The persistent lock file and earlier qualified or malformed final bundles are retained. Manual mode and missing/partial APK assets never touch this namespace or reap files.

At most three deterministic slots per distinct bundled pair are considered; an additional extraction needs the actual pair size plus 32 MiB free space. Affirmatively missing slots may be used and verified slots reused. Only three confirmed occupied-invalid slots produce the persistent repair-exhaustion result; indeterminate I/O or permission errors remain retryable. No existing final-slot replacement, automatic local-model import, uninstall or data clearing is offered as a repair. For confirmed exhaustion, the weighted diagnostic hides futile Retry, directs the user to keep existing data, back up inventory in History, and seek a verified compatible update with a new model bundle. Historical final entries may still add storage; any future final-cache cleanup requires separate reviewed live-path and ownership proof. The isolated tests use synthetic byte arrays and test-private directories only; the cooperative lock coverage is not a proof of adversarial or cross-process races on every Android filesystem, and no actual model is downloaded or tested.
