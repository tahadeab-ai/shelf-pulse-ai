# Manual-only Android prerelease — verification and publication boundaries

This is an implementation candidate, **not an issued release**. The application and the existing AI path remain Apache-2.0 source; no disputed NCNN model files are redistributed. The opt-in `-PmodelFree=true` variant supports manual photo audit, local history, reports and encrypted backup without an AI detector. Live Scan and Video Audit require a qualified model and are unavailable in this variant. No model installer, downloader or arbitrary model import is included.

The proposed immutable release identity is:

- tag: `v2.5.0-manual-rc1` (GitHub **Prerelease**, never Latest);
- package: `com.shelfpulse.ai`, ARM64 only, Android 8+;
- version: 2.5.0 / versionCode 14, subject to the durable issuance check;
- APK: `ShelfPulse-Manual-2.5.0-arm64-v8a.apk`;
- verification assets: `manual-release.json` and `SHA256SUMS.txt`.

The manifest is a **versioned manual-release receipt**, not an OTA discovery manifest. Its schemaVersion 1 records exact source SHA, application ID, release tag, APK file name/URL/size/SHA-256, version code/name, approved signer fingerprint, `distributionMode=manual-photo-audit-no-model`, `channel=manual-prerelease`, `automaticUpdate=false`, `modelAssetsIncluded=false` and the legacy migration origin. Do not rename or upload it as `release.json`. Normal stable OTA discovery and the existing weighted packaging workflow are unchanged. Leave Latest v2.4.0 unchanged.

## Preflight and separate approval

The workflow `.github/workflows/android-manual-prerelease-packaging.yml` is manually dispatched only. It has no push/tag/release trigger, no contents-write permission, and no tag or release creation step. Default dispatch (`sign_candidate=false`, `candidate_artifact_authorized=false`, `reserved_code_14=false`) performs only source tests, lint, unsigned ARM64 build and APK validation. It neither accesses the persistent key nor uploads artifacts. The verifier rejects other package/version/ABI, debuggable or wrong SDK candidates, alignment failure, duplicate/unsafe ZIP paths, non-profile assets, known legacy model bytes and model-like file names. It allows only standard Android dexopt baseline-profile files under assets; this is a structural/hash guard, not a claim to detect arbitrary hidden content in executable resources. Build review must still verify the exact source and native dependency provenance.

**Signing is a separate future operation**, never implied by preflight/merge approval. Before any such dispatch, the owner must approve the exact merged main SHA, persistent-key use, the public-repository downloadable artifact, and reservation of code 14. Confirm the workflow-writer trust boundary and issuance history in [OTA_UPDATES.md](OTA_UPDATES.md). Reject if code 14 has already been reserved/issued, any other signing workflow is active, current Latest or main changed, or the manual tag already exists. A signing rerun is forbidden; a failed or interrupted authorized dispatch conservatively consumes the reserved code. The source gate, owner actor and triggering actor checks, first attempt only, and exact immutable v2.4.0 Latest metadata are required. The gate checks the previously independently reviewed legacy APK's published size/digest metadata without downloading the legacy weighted APK. No model data or model weights are downloaded.

Only after that separate authorization may the sign step use the existing owner-managed PKCS12 secrets `SHELFPULSE_KEYSTORE_B64`, `SHELFPULSE_KEYSTORE_PASSWORD`, `SHELFPULSE_KEY_ALIAS`, `SHELFPULSE_KEY_PASSWORD`. The certificate is pinned before signing and the actual APK signer independently verified afterward:

`70f97c9b4bfbde30c0b77cc584f4f05d7607db07c1541013002a142ef73d3039`

No fallback, key generation or secret printing. APK signature, code/name, alignment, archive/no-model checks, and metadata digest must be revalidated after signing. The only possible retained artifact is the three explicitly authorized files (APK, manual receipt and checksums). GitHub Actions artifacts in a public repository are not owner-private. This is **not a Release**; separate independent verification and explicit release approval are required.

## Publication checklist — not executed by the workflow

1. Record code reservation, exact merged main, review approvals, workflow run and attempt, artifact ID/archive hash and APK/metadata digests in the durable issuance record. Confirm no prior code 14 issuance and no concurrent weighted packaging. Do not reuse code 14 for a future AI build once reserved/issued; the next qualified AI release must use a greater code and a new tag/version.
2. Independently download only the exact approved candidate artifact. Check GitHub API head repo, main SHA, event, completed-success status and artifact identity/digest; require exactly the ordinary file names above and no extras/path traversal/symlinks. Verify each digest and size. In the exact reviewed source, rerun the read-only signed verifier and compare its generated `manual-release.json` with the retained receipt; no keys or model files are needed. Test signed fresh install and functional limits; emulator is not a physical Samsung-device result.
3. Recheck actual latest stable release and main SHA. Only after separate publication permission, create the immutable tag at the approved commit and a draft marked Prerelease with `make_latest=false`. Attach the exact three approved assets; never add a stable `release.json` or replace a previously issued tag/asset. Verify draft IDs/digests, then recheck exact source/latest/release and publish only as approved. Re-read published tag/source/assets and confirm Latest remains v2.4.0. If any mismatch, stop/report; do not overwrite.
4. If a later qualified model is approved for distribution, publish a new higher-code signed release through its separate reviewed workflow. Manual users can update in place only when the same persistent signer, Android package and higher versionCode are actually verified. Do not assume successful device installation.

## Proposed bilingual prerelease-notes content

**Manual-only evaluation; not a stable AI release.** Photo review and manually confirmed counts, local history, reports and encrypted backup are available. No bundled detector or automatic model download/import. Live Scan and Video Audit are unavailable. Existing AI distribution remains blocked pending model rights and accuracy qualification. Emulator and unsigned-build checks are not proof of physical-phone performance.

**One-time signing migration from v2.4.0:** Its original debug key is unavailable. This first persistent-signed APK cannot install over the old application. **Do not uninstall simply to try the candidate.** Uninstall destroys private data (database, catalog, photos, settings, credentials and queues). First export all sessions CSV, every required session JSON and needed PDF/JPEG reports to independently verified private locations outside app storage. Old exports are report preservation, not a full database backup or restore/import. Reconcile pending deliveries; if any irreplaceable data cannot be preserved, keep the old installation. Only after independently verifying reports, accepting this limitation and choosing the separately verified public candidate may the user personally uninstall the old app and install the new one. See [OTA_UPDATES.md](OTA_UPDATES.md) for the full migration procedure.

**إصدار اختباري يدوي فقط، وليس إصدار الذكاء الاصطناعي المستقر.** يمكن مراجعة الصورة وعدّ المنتجات يدوياً وتأكيد الحفظ المحلي والتصدير والنسخ الاحتياطي المشفر. لا يوجد نموذج كشف مضمّن أو تنزيل/استيراد نموذج تلقائي؛ المسح المباشر وتدقيق الفيديو غير متاحين. نتائج المحاكي لا تثبت أداء الهاتف الحقيقي.

**ترحيل توقيع لمرة واحدة من v2.4.0:** لا يمكن تثبيت الإصدار الجديد فوق القديم بسبب فقدان مفتاح التوقيع القديم. لا تحذف التطبيق لتجربة النسخة. احفظ تقارير CSV لجميع الجلسات وJSON لكل جلسة مطلوبة وأي تقارير PDF/JPEG لازمة خارج التطبيق، وافتح النسخ وتحقق منها. هذه التقارير ليست نسخة احتياطية كاملة، ولا يوجد استيراد كامل لبيانات النسخة القديمة. حذف التطبيق يمحو بياناته الخاصة والصور والإعدادات وطوابير المزامنة. إذا لم تتمكن من حفظ بيانات لا يمكن تعويضها فاحتفظ بالتطبيق القديم. الحذف والتثبيت الاختياريان يأتيان فقط بعد التحقق والموافقة على الإصدار الموقّع الفعلي.

## Verified source evidence

- Manual source candidate: `ecd57a1394b6be4c9a83dd71af42df4397d28304`, cleaned product `4a72dc9ed8f6b9ef75e53e536c63a219fc7df223` preserves every remaining application/test/doc file byte-for-byte.
- [Model-free source tests, lint, unsigned ARM64 check](https://github.com/tahadeab-ai/shelf-pulse-ai/actions/runs/51984818372).
- [English emulator acceptance](https://github.com/tahadeab-ai/shelf-pulse-ai/actions/runs/51986505933); [ordinary Arabic RTL switch and cold persistence](https://github.com/tahadeab-ai/shelf-pulse-ai/actions/runs/51989877585); [Arabic emulator acceptance](https://github.com/tahadeab-ai/shelf-pulse-ai/actions/runs/51991079834). Actual picker, local save/history, exports and encrypted backup/restore verified. Marker commands use real VM, not a physical touchscreen.
- No signing, artifact disclosure, tag creation or publication is performed by this source change.
