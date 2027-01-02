"""Qualification-only exact source and JVM receipt verifier."""
import hashlib
import json
import os
import re
import stat
import subprocess
import sys
from pathlib import Path
from xml.etree import ElementTree as ET

BASE = "ea735dd6d2b9e1f48cf4bdd72f60456fbefdb57e"
BRANCH = "refs/heads/qual/manual-review-cta-ea735dd6-v2"
WORKFLOW = ".github/workflows/android-manual-review-cta-qualification.yml"
PINS = {".github/dependabot.yml":"026b090eeec485b9daa29956386f71ca4fc119ef",".github/workflows/android-ci.yml":"81270136adb23fe0cd0e1e861e60c5d2aa01a96c",".github/workflows/android-manual-prerelease-packaging.yml":"6e5184e624ebbd95c6d94bcc6821e7e9d0912688",".github/workflows/android-ota-packaging.yml":"fb6cfa999cf9bf934a22fa44d2c9324fc50a7e5a",".github/workflows/android-release.yml":"07ccfdf6400385cdc70b595fcc298c11dc14d95d",".github/workflows/pdf-operator-notes-actual.yml":"1e0ada73cc5ba825b75076ab7ec7b79225745c64",".github/workflows/report-timezone-actual.yml":"8fd040ea89aea68a8215b4c3f677d0d7f066e038",".github/workflows/room-migration-v6-v8-actual.yml":"3e2718ae61973bac66d467ec756d1d58fa41d16a",".github/workflows/shelf-count-evaluation.yml":"0afeacecd228a4842f4a25d4b0a09efb70a43048",".github/workflows/snap-review-metadata-actual.yml":"dadc1cbc91e4a2095d964c7142fc43868d6110fa",".github/workflows/text-report-share-actual.yml":"98bf24a569ce948b7aa70ee174b9821cdbd9eed6",".gitignore":"032bfb8715381c2909ff22a638538890a727e66f","app/build.gradle.kts":"e89839529d1b42a742577c8af615240e69be980b","app/proguard-rules.pro":"20733839e456064a34c7a958dacac49094d931bc","app/schemas/com.shelfpulse.ai.data.db.ShelfPulseDatabase/6.json":"33ee2db037434583797520c5c3837e8994b89a00","app/schemas/com.shelfpulse.ai.data.db.ShelfPulseDatabase/8.json":"541eea2b8e035ff9f33a4231e8f203afc771c19f","app/src/cloudRoomMigrationTest/java/com/shelfpulse/ai/ReportShareSnapshotFixtureTest.kt":"519641fd9e9c2f3652c719a74cfa329dbe0390a9","app/src/cloudRoomMigrationTest/java/com/shelfpulse/ai/ReportTimeZoneDeviceFixtureTest.kt":"2cc2375e3c34e11ed9255de5b13335e3123d5bfc","app/src/cloudRoomMigrationTest/java/com/shelfpulse/ai/RoomV6ToV8MigrationFixtureTest.kt":"dd18232d17428306f733e64a870e0d3ab184e353","app/src/cloudRoomMigrationTest/java/com/shelfpulse/ai/SnapReviewMetadataFixtureTest.kt":"6a2b905353da7577dad0f44c0897a0e1b32ddd41","app/src/cloudRoomMigrationTest/java/com/shelfpulse/ai/data/export/PdfOperatorNotesRenderTest.kt":"153d55c4022d07ba11404ea5cde2d99a40a74ed9","app/src/main/AndroidManifest.xml":"815ea7658dac11cd708e9805340a3399cc9203f2","app/src/main/assets/models/.gitkeep":"b718a3686e1ebb9b263a43427e756be3a504608a","app/src/main/cpp/CMakeLists.txt":"3ae9ca6f2d80843220c5050a527b246c4ddcab52","app/src/main/cpp/include/bytetrack/bytetrack.h":"85f9fdff7e413460da5df7fb0e12c07477f6c527","app/src/main/cpp/include/bytetrack/kalman_filter.h":"115f91c9c96b100ed260050d0ea08b74f9265adf","app/src/main/cpp/include/bytetrack/strack.h":"bdaa60e2729fc4e50a59e3bcbb0750b4a538e28e","app/src/main/cpp/include/bytetrack_wrapper.h":"544c030fb46cc69565a303b7269f8fa70b5190c6","app/src/main/cpp/include/interfaces.h":"c23c2b50c197969025e1ff39e34a4ae06ef3992d","app/src/main/cpp/include/rgba_preprocess.h":"76796cb1fcb967ba584354c4c7ae6a3d697ff931","app/src/main/cpp/include/rgba_rotation.h":"c193f4af672ff96cc6b02906f23079845667c7db","app/src/main/cpp/include/runtime_candidate_owner.h":"d60d54ef487427714ce33e99664aa06cd37737b6","app/src/main/cpp/include/yolo11_ncnn.h":"d433f3deb40bb0c70bebb0164656e6d8db7153d4","app/src/main/cpp/src/bytetrack_wrapper.cpp":"97046f365f131fa826b5280c175f96771b2aca65","app/src/main/cpp/src/jni_bridge.cpp":"7d8f4370bcc2fb9fb1b32ae3660774e29a8ae8a0","app/src/main/cpp/src/yolo11_ncnn.cpp":"9420b728cec101736b7a2408a6c6b63e3a6fc23e","app/src/main/cpp/tests/test_bytetrack.cpp":"d11643b74cb0adcc99b20031dd8819dcf39ad85f","app/src/main/cpp/tests/test_rgba_preprocess.cpp":"5491daf169098defbe31cf7e00a54b75fcc20fc5","app/src/main/cpp/tests/test_rgba_rotation.cpp":"2efe07ae05268780fdcca06dd94a286a6f734efb","app/src/main/cpp/tests/test_runtime_candidate_owner.cpp":"5e3739231c5fd50ccfd81e272ab5fa40c97e6a34","app/src/main/java/com/shelfpulse/ai/ShelfPulseApplication.kt":"0b87c109c0a2e5e1dda4aa699991365241bb256a","app/src/main/java/com/shelfpulse/ai/data/backup/PortableBackupStagingRegistry.kt":"5c0d9a095428802eb428dc86409127ea03372f06","app/src/main/java/com/shelfpulse/ai/data/backup/PortableInventoryArchive.kt":"65219e0de66cfdc27b2581eb4b673233667c6944","app/src/main/java/com/shelfpulse/ai/data/backup/PortableInventoryDocuments.kt":"f77784d1f1b7ac2eb12d81596682a7a4d326ae0f","app/src/main/java/com/shelfpulse/ai/data/backup/PortableInventoryMetadataCodec.kt":"fe817b2c2031ce9d923f9be88edb13adf6dbc949","app/src/main/java/com/shelfpulse/ai/data/backup/PortableInventorySnapshot.kt":"77b6af30b50a22d5d6f579aa3a10fdfb278fde68","app/src/main/java/com/shelfpulse/ai/data/backup/PrivateEncryptedInventoryExport.kt":"b676db6808b6d24a3dcdb7661837689c0f917f42","app/src/main/java/com/shelfpulse/ai/data/backup/PrivateInventoryPhotoStaging.kt":"3b1a9c37bf89a5e537da40568d2f1620d29e5e21","app/src/main/java/com/shelfpulse/ai/data/backup/RoomPortableInventoryCapture.kt":"59d2bb4334364a7fa1f6b07dac6473efde1ec23c","app/src/main/java/com/shelfpulse/ai/data/backup/RoomPortableInventoryRestore.kt":"2ca736603636faed9889fee270ae12e7d64b5398","app/src/main/java/com/shelfpulse/ai/data/backup/TrustedInventoryPhotoSources.kt":"a095234e959a012cc660091bb0188f8231a72f27","app/src/main/java/com/shelfpulse/ai/data/barcode/BarcodeScannerHelper.kt":"40963c86e47c6ef6ac7814f9467ed72e436fb6f7","app/src/main/java/com/shelfpulse/ai/data/csv/CsvCell.kt":"7823b55c5065bf6c1079c747008ed306caa8cd20","app/src/main/java/com/shelfpulse/ai/data/csv/CsvExporter.kt":"157d4d19075ab3bc33964417c26b415cd803f704","app/src/main/java/com/shelfpulse/ai/data/db/InventoryDao.kt":"b40722588d1c08bfa7933a88f39472f358657734","app/src/main/java/com/shelfpulse/ai/data/db/InventoryEntities.kt":"9b78fd09c0a27467b7e22f81487ee1a8b8923e4b","app/src/main/java/com/shelfpulse/ai/data/db/PortableInventoryDao.kt":"bf80bc8a4a15ec1d52f9818ab3a4d16be607b8cb","app/src/main/java/com/shelfpulse/ai/data/db/ProductCatalogDao.kt":"4586f8789ff997b32c864210b4b4ab6fc74edb7d","app/src/main/java/com/shelfpulse/ai/data/db/ShelfPulseDatabase.kt":"0d7b814b61fe94fdf6609e779d70d8fa8cb1e6e1","app/src/main/java/com/shelfpulse/ai/data/export/AnnotatedShareCache.kt":"750150c5728e02837d58ae2240be2c32ec5d5fdd","app/src/main/java/com/shelfpulse/ai/data/export/ExportManager.kt":"7b3600f3f299fa68b618d5505d206e073335cdc0","app/src/main/java/com/shelfpulse/ai/data/export/PdfOperatorNotes.kt":"f7bfdc3abf8097258e27e28c9a0b9bb62c114e84","app/src/main/java/com/shelfpulse/ai/data/export/PdfReportPublication.kt":"6b2ab9f5b071a886e222fa093d64991cf67a4d3a","app/src/main/java/com/shelfpulse/ai/data/remote/OpenFoodFactsClient.kt":"e14c79f94c10ca994218d4c8dab05e700bf1a78a","app/src/main/java/com/shelfpulse/ai/data/repository/CatalogWriteFence.kt":"3d2c97c5c908faf6d9ef06c0dcc4137eb3c3d082","app/src/main/java/com/shelfpulse/ai/data/repository/InventoryRepository.kt":"8ca9d4d475a8ed56e92d33d31dab671a22d85905","app/src/main/java/com/shelfpulse/ai/data/repository/InventorySnapshotFence.kt":"1c37b437410637bdf025f0cf0dd0049fc07f5825","app/src/main/java/com/shelfpulse/ai/data/storage/OwnedSessionPhotoFiles.kt":"7965c6391946979871dfd74e594c3426a04961a6","app/src/main/java/com/shelfpulse/ai/data/storage/ReportTimeZoneStorage.kt":"06277d2e044f7f6cc396736a3f2d867a8edee4e7","app/src/main/java/com/shelfpulse/ai/data/storage/SessionPhotoStore.kt":"a96e2d1ef6d5984c1a58d06ecfc66aa5ec748d62","app/src/main/java/com/shelfpulse/ai/data/sync/HttpSyncConnector.kt":"c218f42cb87ca901cd3c38c02430778ae62d120a","app/src/main/java/com/shelfpulse/ai/data/sync/InventorySyncConnector.kt":"dafa4a23daf882ea586343540cd5af6097ea95cd","app/src/main/java/com/shelfpulse/ai/data/sync/LocalQueueRetirement.kt":"e27a2068f1cbfc14263597a3a6f06bb930ce82b5","app/src/main/java/com/shelfpulse/ai/data/sync/PayloadFormatter.kt":"88ab8086a7e113b839cfda6abc03d17bcbfe229f","app/src/main/java/com/shelfpulse/ai/data/sync/SyncAuditWorker.kt":"ec48f577f1747f4544b9d2ba7881103eb155f994","app/src/main/java/com/shelfpulse/ai/data/sync/SyncPreferences.kt":"1aa1112f62d1d97b851aec35174441bf562416c9","app/src/main/java/com/shelfpulse/ai/domain/model/DetectionResult.kt":"f2aaa8150d0333c4cae5428d8ec351768742711e","app/src/main/java/com/shelfpulse/ai/domain/model/InventoryNumberInput.kt":"ae09a8b7fdf0c481645b8bd8d524d2fbaed29001","app/src/main/java/com/shelfpulse/ai/domain/model/InventorySession.kt":"f3baccf229537d5b8a7dff4c82f2ffcf5ab850b9","app/src/main/java/com/shelfpulse/ai/domain/model/ManualMarkerCoordinateControls.kt":"d96923ff9f9666dcd2ada23bf53dc9cc77b7a6a0","app/src/main/java/com/shelfpulse/ai/domain/model/ManualMarkerTapRouting.kt":"cbc49b4c41eece47b1072c37f5a4c93f3b0e6d7b","app/src/main/java/com/shelfpulse/ai/domain/model/ReportTimeZone.kt":"d5289e0b48e4412df8ea9019d81f078e2a794911","app/src/main/java/com/shelfpulse/ai/domain/model/Telemetry.kt":"e6c65b990ec883f99dc17fc2c70887f6faecdd67","app/src/main/java/com/shelfpulse/ai/nativebridge/LiveRgbaPacket.kt":"ea9293c176812a4fa3f43d8b20ff90ddf510f0c1","app/src/main/java/com/shelfpulse/ai/nativebridge/ModelAssetValidator.kt":"25779aa9ab85b9d9fe489cfb99f93851730fbe23","app/src/main/java/com/shelfpulse/ai/nativebridge/ModelEpochFence.kt":"f79ee8c1ecc9e8fe4866bff81b3ffd5191f9f45c","app/src/main/java/com/shelfpulse/ai/nativebridge/ModelStartupGate.kt":"9c1a9c44554f4bd39243856d02c86a2e08aa7b77","app/src/main/java/com/shelfpulse/ai/nativebridge/NcnnPairIntegrityVerifier.kt":"9d56af4c2bc7509a4c5474842c0d66d7a7da70bd","app/src/main/java/com/shelfpulse/ai/nativebridge/PackagedModelCache.kt":"a3a8c5d1befbfc211604f4265c7c9807138dbf54","app/src/main/java/com/shelfpulse/ai/nativebridge/ShelfPulseNativeEngine.kt":"de03d47f79e0478d1187a12c1649b08bd8489a30","app/src/main/java/com/shelfpulse/ai/nativebridge/VideoLeaseAdmission.kt":"04df62f7776c34da938aa4fbcbb5319125da949c","app/src/main/java/com/shelfpulse/ai/ui/AdaptiveNavigationLabels.kt":"0f2854764bb18c661106f3aa4e9b5f8ab4427d79","app/src/main/java/com/shelfpulse/ai/ui/MainActivity.kt":"446bab62e61dcb2f3786c49d2909adcecf28c0d4","app/src/main/java/com/shelfpulse/ai/ui/components/AppearanceSettingsDialog.kt":"239c2e2cec81953473e4aabefdf60113fc6e18a5","app/src/main/java/com/shelfpulse/ai/ui/components/BarcodeCameraLease.kt":"ef020804d4191e7dd4da098fd41833b28a11b700","app/src/main/java/com/shelfpulse/ai/ui/components/BarcodeLookupDraft.kt":"d51a79abfa21642f21cb356343bf5c22ce6c183b","app/src/main/java/com/shelfpulse/ai/ui/components/BarcodeScanSheet.kt":"8965e5023ee0939753f5db3db629e2bb9d62a777","app/src/main/java/com/shelfpulse/ai/ui/components/CompactDepthStepper.kt":"b9e8ae591452756b9fe2862d62c208612b09b693","app/src/main/java/com/shelfpulse/ai/ui/components/CoordinateMapper.kt":"2c2199ea1f77c119b02f7a7f29c05c9feaac0cc2","app/src/main/java/com/shelfpulse/ai/ui/components/ImageImportHelper.kt":"9fb90a4da30f0aed3dee62d67b6e1314cf29872a","app/src/main/java/com/shelfpulse/ai/ui/components/InteractiveBoundingBoxCanvas.kt":"577b74c7d609b43372ef7235f1fdabdb845671d8","app/src/main/java/com/shelfpulse/ai/ui/components/LanguageSwitcher.kt":"24b0c6fcac76fad7586d4a40df966ae188637edb","app/src/main/java/com/shelfpulse/ai/ui/components/ManualMarkerControlsDialog.kt":"a27b2262ad2e7b5bae940101275786e9528bbb4f","app/src/main/java/com/shelfpulse/ai/ui/components/ReportTimeZoneDialog.kt":"310a6fe4b938ddb847ebbf42470e4afcf26f9395","app/src/main/java/com/shelfpulse/ai/ui/components/TelemetryChip.kt":"b29e929c05bd4ecad51e003cbfd3a0a6cf260bfe","app/src/main/java/com/shelfpulse/ai/ui/screens/CameraScreenLifetime.kt":"3481c2df00d918b68497ea2270be8b3669328bb3","app/src/main/java/com/shelfpulse/ai/ui/screens/HistoryPhotoPreview.kt":"00e44414385917dce9df96e7ae324c549fbcecea","app/src/main/java/com/shelfpulse/ai/ui/screens/HistoryScreen.kt":"5a43ad0e70db2e980f073d9c6e767c5fd85d90a8","app/src/main/java/com/shelfpulse/ai/ui/screens/LiveScanScreen.kt":"c82ed7bcacb22315aa882565b6267437e6091f4d","app/src/main/java/com/shelfpulse/ai/ui/screens/ModelDiagnosticScreen.kt":"7539cc0f117a0a7f54a1be9929557272adffa1b5","app/src/main/java/com/shelfpulse/ai/ui/screens/PhotoImportWorker.kt":"8011954e15c6ad97ab7c5acadf2f0ededff77e6d","app/src/main/java/com/shelfpulse/ai/ui/screens/PortableBackupDialog.kt":"72e5ba5cfcc45e2f2b734ef2b555e719b4bcef13","app/src/main/java/com/shelfpulse/ai/ui/screens/RetiredLiveScanScreen.kt":"a49dcf9433b080a3dc0a9092ff6fbd468f3616f1","app/src/main/java/com/shelfpulse/ai/ui/screens/SnapCaptureAttempt.kt":"0bc6e1bd44134bec92e5ead0b3c81c0d73e0361b","app/src/main/java/com/shelfpulse/ai/ui/screens/SnapPhotoPicker.kt":"e8a8f4ca8160bebb506b7ca00734f7b8bf90a8a9","app/src/main/java/com/shelfpulse/ai/ui/screens/SnapVerifyScreen.kt":"60227cc74dc1c53674537bd85eb844a914cdaa1b","app/src/main/java/com/shelfpulse/ai/ui/screens/UpdateDialog.kt":"1d87b6a82ab05149746544c95d547fef58f024a1","app/src/main/java/com/shelfpulse/ai/ui/screens/VideoAuditScreen.kt":"a5f82dc382dd6a901fd3e34192f583a1f9d9d59b","app/src/main/java/com/shelfpulse/ai/ui/theme/Color.kt":"22908f1acf567229d93f42649d83ad8961cafc4a","app/src/main/java/com/shelfpulse/ai/ui/theme/HistoryPalette.kt":"c1488b00c06073f76563e2724061385e31e5bf20","app/src/main/java/com/shelfpulse/ai/ui/theme/ShelfPulseThemeStorage.kt":"e87eab6d5daf2e8691f96a94cdd94d92b33abc94","app/src/main/java/com/shelfpulse/ai/ui/theme/Theme.kt":"691dd8d4a925d61ad5ef1007673f5baa83ec1ebd","app/src/main/java/com/shelfpulse/ai/ui/theme/ThemeFoundation.kt":"6a0cc987314b21285b07270e64703f41425121ac","app/src/main/java/com/shelfpulse/ai/ui/theme/ThemeMode.kt":"5af945f21dff256adee67a064b8b1e0c2b564172","app/src/main/java/com/shelfpulse/ai/ui/theme/Type.kt":"971f98be48cea156d3be24d33db9aeaeca91953f","app/src/main/java/com/shelfpulse/ai/ui/util/LocaleHelper.kt":"f70db5e86ee3304519d7ca8c8ea5e70deaa1b6c2","app/src/main/java/com/shelfpulse/ai/ui/viewmodel/DraftCompletion.kt":"1c272c2c866ec1e2492241053b557b68d2dc0e13","app/src/main/java/com/shelfpulse/ai/ui/viewmodel/HistoryViewModel.kt":"f30e8bd34d0aef06dbf95a15e7204b2693c11bd2","app/src/main/java/com/shelfpulse/ai/ui/viewmodel/LiveScanViewModel.kt":"033daeba0ec4af3f8f5ef68f5d2da64c28eea88e","app/src/main/java/com/shelfpulse/ai/ui/viewmodel/PickerAdmission.kt":"6d76db4c462d98253893cbf63470ed9d4ce35a55","app/src/main/java/com/shelfpulse/ai/ui/viewmodel/PortableBackupViewModel.kt":"9869d0f12242954243e38e96509fa54324eafdf0","app/src/main/java/com/shelfpulse/ai/ui/viewmodel/SnapVerifyViewModel.kt":"2629e54af03985a83d0b668a136d108c63a448b0","app/src/main/java/com/shelfpulse/ai/ui/viewmodel/VideoAuditViewModel.kt":"5070a3254b1bb1c480d4c420d651360a47d7d440","app/src/main/java/com/shelfpulse/ai/update/AppUpdater.kt":"a54f4ce8a8f53fbec67d455b37a9cc166c276c90","app/src/main/java/com/shelfpulse/ai/update/ReleaseContract.kt":"086297e2840ad8a174cb494f464ade373057d0b7","app/src/main/java/com/shelfpulse/ai/update/UpdateCacheOwnership.kt":"044b724eb380c7352ae8ed3b439ea2ab82e9e340","app/src/main/res/drawable/ic_launcher_background.xml":"54b847c81e83de4678f0b025eb3dd33767726c88","app/src/main/res/drawable/ic_launcher_foreground.xml":"6f9c27cafb595d96d6fdf1822ba4f0be9e368001","app/src/main/res/drawable/ic_launcher_monochrome.xml":"cfedbebf1e96da97c561e62c56ba97bcbba89734","app/src/main/res/mipmap-anydpi-v26/ic_launcher.xml":"8fde45638ac86d7eaeea3d6cc170ab0bf8587dd4","app/src/main/res/mipmap-anydpi-v26/ic_launcher_round.xml":"8fde45638ac86d7eaeea3d6cc170ab0bf8587dd4","app/src/main/res/values-ar/export_messages.xml":"8f94cf8fc198fb740281429a916e03414aedaf18","app/src/main/res/values-ar/strings.xml":"706183e2ef06b36758c2c8f6b19adac0c4fafa69","app/src/main/res/values/export_messages.xml":"2cb767ff898ada758a465aeb6fe560b8a2a45070","app/src/main/res/values/strings.xml":"c0eb909d479f6cafcf2aa8108b5b339e60f6b14b","app/src/main/res/values/themes.xml":"bc987886135f3b0f6843b2effb45cf57033a52c3","app/src/main/res/xml/backup_rules.xml":"5952a63ed588fd6f71db6c6a2c225478cccf4295","app/src/main/res/xml/data_extraction_rules.xml":"972c434a267b8735e810bdbc345b6e0da5c2629a","app/src/main/res/xml/file_paths.xml":"c1fc9957fb6308019de90f0ab9b343a7bc710ae0","app/src/main/res/xml/update_paths.xml":"98831379bc6fb41fddc06e8a5ecc402e5bba2941","app/src/test/java/com/shelfpulse/ai/BarcodeCameraLeaseTest.kt":"41a528fcbb4aeb99a398299e379e331bcbfa3ca3","app/src/test/java/com/shelfpulse/ai/CoordinateMapperTest.kt":"edcdc457dbb810a807e39d85b70fb1a30dee0c99","app/src/test/java/com/shelfpulse/ai/CountAdjustmentTest.kt":"714d76145af9e3476c0f935114641d31e1bdc280","app/src/test/java/com/shelfpulse/ai/CsvExporterTest.kt":"e364aeb155d55289a6c6a772c863cbfeb38edb39","app/src/test/java/com/shelfpulse/ai/DepthAndVarianceTest.kt":"ca4dc9ebffbd4e94282645523a36fa75c8052a24","app/src/test/java/com/shelfpulse/ai/ExportManagerTest.kt":"a84ed83f69194952fcf8eaf7874bd1541e5116a3","app/src/test/java/com/shelfpulse/ai/HistoryAccessibilityStringsTest.kt":"2c68d1bbb5841c7647f861e6732b73456f3bbf0d","app/src/test/java/com/shelfpulse/ai/InventoryNumberInputTest.kt":"479a93646d56192655ed731f960a201633f7a803","app/src/test/java/com/shelfpulse/ai/LiveRgbaPacketTest.kt":"e7312d388fcafe9c2401c9de38347d382a774283","app/src/test/java/com/shelfpulse/ai/ManifestThemeTest.kt":"c6139f23c23ffa3ed48b0744a8a13b95a1b8c284","app/src/test/java/com/shelfpulse/ai/ManualPhotoReviewTest.kt":"313fa7263d82b25844d9e972ab637999d2d2b8a5","app/src/test/java/com/shelfpulse/ai/ModelStartupGateTest.kt":"8e469d3d8fbd04277ad716650ed287fbe665c40d","app/src/test/java/com/shelfpulse/ai/OpenFoodFactsHttpFailureTest.kt":"61eb492c9c4cdd5dc4ca83c1705fe17de65a0538","app/src/test/java/com/shelfpulse/ai/OpenFoodFactsParserTest.kt":"dcdcc788f369e98f3cac4b16cfee09e307098641","app/src/test/java/com/shelfpulse/ai/OpenFoodFactsTransportTest.kt":"404791e17f2016e28e21a0ebd93527f45140744c","app/src/test/java/com/shelfpulse/ai/PayloadFormatterTest.kt":"573fc570741892ef1462cb3e1c4f9c248590da95","app/src/test/java/com/shelfpulse/ai/PhotoScanStatusTest.kt":"50856f899a870e084164f2ed1ee4bf489fd62cee","app/src/test/java/com/shelfpulse/ai/ReportTimeZoneTest.kt":"b5b3401296fa70acb0e0a3e21486ddb1407a2315","app/src/test/java/com/shelfpulse/ai/StoreSummaryTest.kt":"eacd1817c9a544824d93b09c945403a348038f78","app/src/test/java/com/shelfpulse/ai/SyncIntegrationTest.kt":"90e4326b4b9977be1e143f857ec54b7b3d23a792","app/src/test/java/com/shelfpulse/ai/TrackingRegressionTest.kt":"08b328f0a9a66d5536ed0d760f8f1ae153bdb787","app/src/test/java/com/shelfpulse/ai/VideoAuditCompletionTest.kt":"0e945b8f9e1fb58e1b6aba4bb9292b8a1f9d9109","app/src/test/java/com/shelfpulse/ai/ViewModelStateTest.kt":"8f6c04f49a477c8f1b6a09f7e10dd2aacc6c7874","app/src/test/java/com/shelfpulse/ai/data/backup/PortableBackupStagingRegistryTest.kt":"9cebe9412a585c9fe5352a7242ac92bf43bdf19e","app/src/test/java/com/shelfpulse/ai/data/backup/PortableInventoryArchiveTest.kt":"d375587984f9be9e5190cc67932353990e0c52d3","app/src/test/java/com/shelfpulse/ai/data/backup/PortableInventoryCaptureTest.kt":"20ce1269b573f75811b2202b6d673c9bac98c0ff","app/src/test/java/com/shelfpulse/ai/data/backup/PortableInventoryMetadataCodecTest.kt":"dcf21c33b9c58e4f30ff220a7a33e93136e10712","app/src/test/java/com/shelfpulse/ai/data/backup/PortableInventorySnapshotTest.kt":"14b1903a346158d36bf465dd3a95e6b435e63eac","app/src/test/java/com/shelfpulse/ai/data/backup/PrivateEncryptedInventoryExportTest.kt":"d980b4fac6859fef99c387d0962126a7e1e458b2","app/src/test/java/com/shelfpulse/ai/data/backup/PrivateInventoryPhotoStagingTest.kt":"7f7cdae1318759322e5e5a31625d6d8d18d07923","app/src/test/java/com/shelfpulse/ai/data/backup/RestoredInventoryPhotoFolderTest.kt":"e63dad2dbc5800ffec2ffbb591c0b584dd99b465","app/src/test/java/com/shelfpulse/ai/data/backup/TrustedInventoryPhotoSourcesTest.kt":"c299cdb364385ef9bb9638b117342778023858ea","app/src/test/java/com/shelfpulse/ai/data/backup/VerifiedBackupDocumentCopyTest.kt":"a5628903170e186fb7d34e142529da5523b944e0","app/src/test/java/com/shelfpulse/ai/data/export/AnnotatedShareCacheTest.kt":"c31ded856718026a16f57965bcbf6d226262136d","app/src/test/java/com/shelfpulse/ai/data/export/PdfReportPublicationTest.kt":"4219aedd43ba78e059cea5574565cc20117cef4a","app/src/test/java/com/shelfpulse/ai/data/export/ReportShareCacheTest.kt":"7ba2273d2bbfe2752b5a31af48a022d83ea5fbb1","app/src/test/java/com/shelfpulse/ai/data/repository/CatalogWriteFenceTest.kt":"c52603c9fcb8113575742ef1e2f84042a2f633a8","app/src/test/java/com/shelfpulse/ai/data/repository/InventorySnapshotFenceTest.kt":"a0b6585c5e97be1c23e1aa228e474493d45a7689","app/src/test/java/com/shelfpulse/ai/data/storage/OwnedSessionPhotoFilesTest.kt":"c8aea21344a660016884a520dab00f3db94e2ea8","app/src/test/java/com/shelfpulse/ai/data/sync/LocalQueueRetirementTest.kt":"4babdd55bfba880754970f51c78bafa68e94a914","app/src/test/java/com/shelfpulse/ai/data/sync/SyncBindingTest.kt":"b3e742b4bb0636b415dea293ecb96e512fb5ecdf","app/src/test/java/com/shelfpulse/ai/domain/model/ManualMarkerCoordinateControlsTest.kt":"332478af017d440490ccfe8c63c7acc1035a76f4","app/src/test/java/com/shelfpulse/ai/domain/model/ManualMarkerTapRoutingTest.kt":"2d8df9a1fc0f3baa27505828ccf8234d6b06749a","app/src/test/java/com/shelfpulse/ai/nativebridge/ModelEpochFenceTest.kt":"9cd02bf901911587b6b5746141caa503245043e5","app/src/test/java/com/shelfpulse/ai/nativebridge/NativeManualBuildBoundaryTest.kt":"339e0bd4be6c3f1ef9f4844fb8ef3524c95e17aa","app/src/test/java/com/shelfpulse/ai/nativebridge/NcnnPairIntegrityVerifierTest.kt":"45d441270847481ba37428b6ee5867dabdaba70b","app/src/test/java/com/shelfpulse/ai/nativebridge/PackagedModelCacheTest.kt":"6b5f68a7011ed5786f8bd315b65afe432c75cf88","app/src/test/java/com/shelfpulse/ai/nativebridge/VideoLeaseRetirementTest.kt":"45f21e42f7c81c8890e2e5036d2b998428c2ef2d","app/src/test/java/com/shelfpulse/ai/ui/AdaptiveNavigationLabelsTest.kt":"0ac3ec9ea883bb0a00354dc969d5ddcb5b2e6b0c","app/src/test/java/com/shelfpulse/ai/ui/components/BarcodeLookupDraftTest.kt":"d08705cf56b2e7f5e208487e3c311119d402a60a","app/src/test/java/com/shelfpulse/ai/ui/screens/CameraScreenLifetimeTest.kt":"b4b3cf979d192002e35e5dfaf48fb414ab070717","app/src/test/java/com/shelfpulse/ai/ui/screens/OtaInstallControlsTest.kt":"15c1b8e2303f3cd748dff040557d914867875d88","app/src/test/java/com/shelfpulse/ai/ui/screens/PhotoImportWorkerTest.kt":"198225b9fb53ad3e0a4ba42effa6ecff8ae7633a","app/src/test/java/com/shelfpulse/ai/ui/screens/SnapCaptureAttemptTest.kt":"176e080fe6146c7f016c46e14527157cf8a38ffc","app/src/test/java/com/shelfpulse/ai/ui/screens/SnapPhotoPickerLifecycleTest.kt":"c99f72dcab3e6d533f0804c32080c6846ddde0b6","app/src/test/java/com/shelfpulse/ai/ui/theme/HistoryPaletteTest.kt":"c10d07fa2e15852221be1e28c1ea6031e8af4d78","app/src/test/java/com/shelfpulse/ai/ui/theme/ShelfPulseThemeStorageTest.kt":"bf0c6d703600072ab55f66efc9c15adf55e82746","app/src/test/java/com/shelfpulse/ai/ui/theme/ThemeFoundationTest.kt":"1f3bc9cb10a62385cbd70b8d97cde0745b23aa66","app/src/test/java/com/shelfpulse/ai/ui/viewmodel/DraftCompletionTest.kt":"443f83a89d8b9b3fa50f7c0d1afd22004364a4bb","app/src/test/java/com/shelfpulse/ai/ui/viewmodel/InventoryAdmissionTest.kt":"acc813995229a00b87d585390bf5b9b629f01e66","app/src/test/java/com/shelfpulse/ai/ui/viewmodel/LiveInitialRetryGateTest.kt":"756b922b8145d0e42159540064088b3d05e42cf9","app/src/test/java/com/shelfpulse/ai/ui/viewmodel/ManualMarkerModeGenerationTest.kt":"eeb9ca3af1d4f4ba07568c320f7e081e6057233e","app/src/test/java/com/shelfpulse/ai/ui/viewmodel/ManualPickerAdmissionTest.kt":"6537fd720877a5ddb680ea38d45a2439a9c59cd0","app/src/test/java/com/shelfpulse/ai/ui/viewmodel/PickerAdmissionOutstandingTest.kt":"8008e9c90cfb7e6d4d9499e8b7e963c0043228a3","app/src/test/java/com/shelfpulse/ai/ui/viewmodel/PortableBackupViewModelTest.kt":"202f3d53dfc5d4ba71b303433e4c3e8bf471ccb9","app/src/test/java/com/shelfpulse/ai/ui/viewmodel/SnapVerifyLowConfidenceHintTest.kt":"254111f7f99eab750d865f74f04105f64910dc69","app/src/test/java/com/shelfpulse/ai/ui/viewmodel/TextReportHandoffFailureTest.kt":"611611f2e2d2c90dd8d87ccac7b90b26b8feb4b2","app/src/test/java/com/shelfpulse/ai/update/ReleaseContractTest.kt":"705563349aef763f83ece45ce023a2740bb7f5e2","app/src/test/java/com/shelfpulse/ai/update/RetainedUpdateRecoveryTest.kt":"879b19c19379a1c5e3966e255422ede6c9f211b9","app/src/test/java/com/shelfpulse/ai/update/UpdateCacheOwnershipTest.kt":"35f49c35bb77fd938a49def41520c7e559fc03a9","build.gradle.kts":"0ae4042672f91731280c23922f15ad2094af48d0","gradle.properties":"f6fe20de4a25e1c9758fa7abf1520f6aa1bfaf8f","gradle/libs.versions.toml":"534e620165115c033803a7cf0c8df03364daa68a","gradle/wrapper/gradle-wrapper.jar":"2c3521197d7c4586c843d1d3e9090525f1898cde","gradle/wrapper/gradle-wrapper.properties":"09523c0e5490700d1a647ecf95309b5f7f9a8199","gradlew":"d8e2c38cbf780282d94b8d5310bfc4f9c60df076","gradlew.bat":"f4d72774b2b64221f4ac7b44097004be8cf1943a","scripts/benchmark_adb.ps1":"563575cf6d4fefd0b482dc85c580cf7fdee8fa29","scripts/benchmark_adb.sh":"4aa39309e55e8a057f2a217c8cfe0ccf7e7a5911","scripts/evaluate_shelf_counts.py":"95129e8395dd07fb890aa098529d37d43cb2f082","scripts/fetch_models.ps1":"bd113d6dc077d52b1b3fa62a616c92b986c658ae","scripts/fetch_models.sh":"a3d924d1dcdf8da7d68b73d6a2e54cd83f9015af","scripts/fetch_native_deps.ps1":"e943ba69b8a3f47b1719080f1fc9c1aab2821cbd","scripts/fetch_native_deps.sh":"d70d27f0ec7a1d0f39fd8039df650d172a994d3e","scripts/manual_prerelease_metadata.py":"90c6b56634e9801e44fc4968f325d6be17ce0916","scripts/ota_release_metadata.py":"ca06ad8bba5b5616385b05a452c4ca344f6995e5","scripts/test_manual_prerelease_metadata.py":"ed0392e4ecb6a1bca3ddb7b62d245d3cb0cb94c2","scripts/test_ota_release_models.py":"b59ba3280824c054580035bb54449125d22eb0a6","scripts/tests/test_evaluate_shelf_counts.py":"a567316b3870f37531890eda22a797b99196f32a","settings.gradle.kts":"fa035607800c463563c8da10009a7d3f611c34b6"}
CARRIERS = {"qualifications/manual-review-cta-v2/file1.fixture":{"target":"app/src/main/java/com/shelfpulse/ai/ui/MainActivity.kt","pre":"446bab62e61dcb2f3786c49d2909adcecf28c0d4","post":"52bf6b1ae6a1153d78d688acf59d60e3b2e20146","bytes":43706},"qualifications/manual-review-cta-v2/file2.fixture":{"target":"app/src/main/res/values/strings.xml","pre":"c0eb909d479f6cafcf2aa8108b5b339e60f6b14b","post":"2731b718e8fb84c8a2f7bd3829f9a3f3039f85d7","bytes":34122},"qualifications/manual-review-cta-v2/file3.fixture":{"target":"app/src/main/res/values-ar/strings.xml","pre":"706183e2ef06b36758c2c8f6b19adac0c4fafa69","post":"519f024cde1879780cfe6c588ac8e98a255447eb","bytes":43973},"qualifications/manual-review-cta-v2/file4.fixture":{"target":"app/src/main/java/com/shelfpulse/ai/ui/ManualReviewEntry.kt","pre":None,"post":"802f002174ca2c7840d358e6efbf48bc12a3878c","bytes":3054},"qualifications/manual-review-cta-v2/file5.fixture":{"target":"app/src/test/java/com/shelfpulse/ai/ui/ManualReviewEntryTest.kt","pre":None,"post":"438005c27857bb71dbeb1d879fe316c013420726","bytes":8686}}
GRAPH = "qualifications/manual-review-cta-v2/exact-jvm-graph.init.gradle"
GRAPH_BLOB = "1a3a08dca7e55e187efb8017c44a321484275597"
DELTA = {"qualifications/manual-review-cta-v2/file1.fixture":"A","qualifications/manual-review-cta-v2/file2.fixture":"A","qualifications/manual-review-cta-v2/file3.fixture":"A","qualifications/manual-review-cta-v2/file4.fixture":"A","qualifications/manual-review-cta-v2/file5.fixture":"A","qualifications/manual-review-cta-v2/exact-jvm-graph.init.gradle":"A","qualifications/manual-review-cta-v2/qualify.py":"A",".github/workflows/android-manual-review-cta-qualification.yml":"A"}
TESTS = {
    "com.shelfpulse.ai.ui.ManualReviewEntryTest": [
        "manualLiveAndVideoEachOfferSnapOnly",
        "packagedBackgroundAndUnrelatedDestinationsOfferNothing",
        "currentAdmissionIsRecheckedAtClick",
        "rapidClickAfterNavigationCannotDispatchAgain",
        "roundTripAndResumeDoNotReviveOldEntry",
        "shortcutKeepsCameraDeferredEvenWithPermission",
        "explicitEnableRequiresLiveExactDeferredOwner",
        "recreatedDeferredRouteRequiresFreshEnableOwner",
        "modalRoundTripRevokesReviewAndCameraOwnersBeforeVisibilityChanges",
        "publicationRechecksCurrentProfileLifecycleAndModal",
        "staleHistoryCallbackCannotOpenModalFromOtherTabOrBackground"
    ]
}


def need(ok):
    if not ok:
        raise RuntimeError("SHELFPULSE_MANUAL_CTA_QUALIFICATION_HOLD")


def git(repo, *args):
    return subprocess.check_output(["git", "-C", str(repo), *args], text=True).strip()


def stamp(st):
    return (st.st_dev, st.st_ino, st.st_mode, st.st_uid, st.st_nlink,
            st.st_size, st.st_mtime_ns, st.st_ctime_ns)


def regular_bytes(path, cap=2 * 1024 * 1024):
    st = path.lstat()
    need(stat.S_ISREG(st.st_mode) and st.st_uid == os.getuid() and
         st.st_nlink == 1 and 0 <= st.st_size <= cap)
    need(path.resolve(strict=True) == path)
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK | os.O_CLOEXEC)
    with os.fdopen(fd, "rb") as stream:
        need(stamp(os.fstat(stream.fileno())) == stamp(st))
        data = stream.read(cap + 1)
        need(len(data) == st.st_size and stamp(os.fstat(stream.fileno())) ==
             stamp(st) == stamp(path.lstat()))
    return data


def git_blob(data):
    return hashlib.sha1(b"blob " + str(len(data)).encode("ascii") + b"\0" + data).hexdigest()


def blob(path):
    return git_blob(regular_bytes(path))


def tree(repo, ref):
    result = subprocess.check_output(["git", "-C", str(repo), "ls-tree", "-r", "-z", ref])
    rows = {}
    for row in result.split(b"\0"):
        if not row:
            continue
        metadata, name = row.split(b"\t", 1)
        mode, kind, oid = metadata.decode("ascii").split()
        path = name.decode("utf-8", "strict")
        need(path not in rows)
        rows[path] = (mode, kind, oid)
    return rows


def status(repo, ignored=False):
    args = ["status", "--porcelain", "-z", "--untracked-files=all"]
    if ignored:
        args.append("--ignored=matching")
    raw = subprocess.check_output(["git", "-C", str(repo), *args])
    return {item.decode("utf-8", "strict") for item in raw.split(b"\0") if item}


def primary():
    repo = Path(os.environ["GITHUB_WORKSPACE"]).resolve(strict=True)
    head = git(repo, "rev-parse", "HEAD")
    event = json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text(encoding="utf-8"))
    need(head == os.environ["GITHUB_SHA"] and git(repo, "rev-list", "--parents", "-n", "1", head) == f"{head} {BASE}")
    need(git(repo, "rev-parse", BASE + "^{tree}") == "201c1a6ed0a409ec739541a487284ff0de119f1b")
    need(event.get("before") == "0"*40 and event.get("after") == head and event.get("ref") == BRANCH and
         event.get("created") is True and event.get("deleted") is False and event.get("forced") is False and
         event.get("sender", {}).get("login") == "tahadeab-ai" and event.get("sender", {}).get("id") == 298242713)
    need(os.environ["GITHUB_REF"] == BRANCH and os.environ["GITHUB_EVENT_NAME"] == "push" and
         os.environ["GITHUB_RUN_ATTEMPT"] == "1" and os.environ["GITHUB_REPOSITORY"] == "tahadeab-ai/shelf-pulse-ai" and
         os.environ["GITHUB_WORKFLOW_SHA"] == head and
         os.environ["GITHUB_WORKFLOW_REF"] == f"tahadeab-ai/shelf-pulse-ai/{WORKFLOW}@{BRANCH}")
    need(len(PINS) == 240 and len(CARRIERS) == 5 and len(DELTA) == 8)
    need(sorted(git(repo, "diff", "--name-status", "--no-renames", BASE, head).splitlines()) ==
         sorted(f"{state}\t{path}" for path,state in DELTA.items()))
    before, after = tree(repo, BASE), tree(repo, head)
    need(len(before) == 338 and set(after) == set(before) | set(DELTA))
    need(all(after[path] == row for path, row in before.items()))
    for path in DELTA:
        need(path not in before and after[path][:2] == ("100644", "blob"))
    for path, digest in PINS.items():
        need(before[path][2] == after[path][2] == digest and before[path][1] == after[path][1] == "blob")
        need(blob(repo / path) == digest)
    for path, row in CARRIERS.items():
        need(after[path][2] == row["post"] and blob(repo / path) == row["post"])
        need((repo/path).stat().st_size == row["bytes"])
        if row["pre"] is None:
            need(row["target"] not in before and row["target"] not in after)
        else:
            need(before[row["target"]][2] == row["pre"] and after[row["target"]][2] == row["pre"])
    need(after[GRAPH][2] == GRAPH_BLOB and blob(repo / GRAPH) == GRAPH_BLOB)
    for path in (WORKFLOW, "qualifications/manual-review-cta-v2/qualify.py"):
        need(blob(repo/path) == after[path][2])
    need(not status(repo, ignored=True))
    no_native_or_model(repo)
    print("SHELFPULSE_MANUAL_CTA_PRIMARY_SOURCE_PASS delta=8 pins=240")
    return repo, head


def root():
    temp = Path(os.environ["RUNNER_TEMP"]).resolve(strict=True)
    owned = Path(os.environ["SHELFPULSE_MANUAL_CTA_ROOT"])
    st = owned.lstat()
    need(owned.is_absolute() and owned.parent == temp and owned.resolve(strict=True) == owned and
         owned.name.startswith("shelfpulse-manual-review-cta.") and stat.S_ISDIR(st.st_mode) and
         st.st_uid == os.getuid() and stat.S_IMODE(st.st_mode) == 0o700)
    return owned


def stage_path(profile):
    need(profile == "manual")
    path = root() / ("stage-" + profile)
    need(path.resolve(strict=True) == path and stat.S_ISDIR(path.lstat().st_mode))
    return path


def no_native_or_model(repo):
    for rel in ("app/src/main/cpp/third_party", "third_party", "downloads",
                "app/.cxx", "app/.externalNativeBuild", "app/src/main/jniLibs",
                "app/build/intermediates/cxx", "app/build/intermediates/merged_native_libs",
                "app/build/outputs/apk", "app/build/outputs/bundle"):
        path = repo / rel
        need(not path.exists() and not path.is_symlink())
    source = repo / "app/src"
    marker = source / "main/assets/models/.gitkeep"
    need(blob(marker) == "b718a3686e1ebb9b263a43427e756be3a504608a")
    for directory in source.iterdir():
        need(not directory.is_symlink())
        if not directory.is_dir():
            continue
        assets = directory / "assets"
        if not assets.exists():
            need(not assets.is_symlink())
            continue
        need(stat.S_ISDIR(assets.lstat().st_mode) and assets.resolve(strict=True) == assets)
        for child in assets.iterdir():
            need(child == marker.parent and stat.S_ISDIR(child.lstat().st_mode))
            need(list(child.iterdir()) == [marker])
    for path in (repo/"app/build", repo/"build"):
        if path.exists():
            need(stat.S_ISDIR(path.lstat().st_mode) and path.resolve(strict=True) == path)
            need(not any(x.suffix.lower() in (".apk",".aab",".so",".gguf",".onnx",".tflite",".safetensors",".litertlm") for x in path.rglob("*")))


def resources(staged):
    for locale, value in (
        ("values", "Open manual photo review"),
        ("values-ar", "فتح مراجعة الصور يدوياً"),
    ):
        rel=f"app/src/main/res/{locale}/strings.xml"
        raw=regular_bytes(staged/rel)
        addition=f'    <string name="manual_open_photo_review">{value}</string>\n'.encode("utf-8")
        need(raw.count(addition)==1 and git_blob(raw.replace(addition,b"",1))==PINS[rel])
        need(b"<!DOCTYPE" not in raw and b"<!ENTITY" not in raw)
        parsed=ET.fromstring(raw)
        entries=[node for node in parsed.iter() if node.attrib.get("name")=="manual_open_photo_review"]
        need(parsed.tag=="resources" and len(entries)==1 and entries[0] in list(parsed) and
             entries[0].tag=="string" and entries[0].attrib=={"name":"manual_open_photo_review"} and
             entries[0].text==value and not list(entries[0]))
    print("SHELFPULSE_MANUAL_CTA_BILINGUAL_RESOURCE_SOURCE_PASS locales=2")


def stage(profile, copy=False):
    repo, head = primary()
    staged = stage_path(profile)
    need(git(staged, "rev-parse", "HEAD") == head and git(staged, "rev-parse", "--show-toplevel") == str(staged))
    need(not git(staged, "diff", "--cached", "--name-status"))
    by_target = {row["target"]: row for row in CARRIERS.values()}
    if copy:
        need(not status(staged, ignored=True))
        for path,digest in PINS.items():
            need(blob(staged/path)==digest)
        for carrier,row in CARRIERS.items():
            source = staged/carrier
            need(blob(source)==row["post"])
            target = staged/row["target"]
            need(target.parent.resolve(strict=True)==target.parent)
            raw = regular_bytes(source, row["bytes"])
            need(len(raw)==row["bytes"] and git_blob(raw)==row["post"])
            need(target.parent.stat().st_uid==os.getuid())
            if row["pre"] is None:
                need(not target.exists() and not target.is_symlink())
                fd = os.open(target, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW | os.O_CLOEXEC, 0o600)
                with os.fdopen(fd,"wb") as output:
                    output.write(raw)
            else:
                st=target.lstat()
                need(stat.S_ISREG(st.st_mode) and st.st_uid==os.getuid() and st.st_nlink==1 and 0<st.st_size<=2*1024*1024)
                fd = os.open(target, os.O_RDWR | os.O_NOFOLLOW | os.O_NONBLOCK | os.O_CLOEXEC)
                with os.fdopen(fd,"r+b") as output:
                    need(stamp(os.fstat(output.fileno()))==stamp(st))
                    existing=output.read(st.st_size+1)
                    need(len(existing)==st.st_size and git_blob(existing)==row["pre"] and
                         stamp(os.fstat(output.fileno()))==stamp(st)==stamp(target.lstat()))
                    output.seek(0)
                    output.write(raw)
                    output.truncate()
            need(blob(target)==row["post"])
        no_native_or_model(staged)
    expected = {("?? " if row["pre"] is None else " M ") + row["target"] for row in CARRIERS.values()}
    actual = status(staged, ignored=True)
    need(expected <= actual and actual-expected <= {"!! app/build/", "!! build/"})
    for path,digest in PINS.items():
        need(blob(staged/path)==by_target[path]["post"] if path in by_target else blob(staged/path)==digest)
    for carrier,row in CARRIERS.items():
        need(blob(staged/carrier)==row["post"] and blob(staged/row["target"])==row["post"])
    need(blob(staged/GRAPH)==GRAPH_BLOB)
    need(not (staged/".gradle").exists() and not (staged/".gradle").is_symlink() and
         not (staged/".kotlin").exists() and not (staged/".kotlin").is_symlink())
    no_native_or_model(staged)
    resources(staged)
    print("SHELFPULSE_MANUAL_CTA_STAGED_KOTLIN_SOURCE_PASS profile="+profile+" changes=5 original_cpp=1")


def report(profile, start):
    stage(profile)
    staged=stage_path(profile)
    cfg=staged/"app/build/generated/source/buildConfig/debug/com/shelfpulse/ai/BuildConfig.java"
    st=cfg.lstat()
    need(stat.S_ISREG(st.st_mode) and cfg.resolve(strict=True)==cfg and 0<st.st_size<=262144 and st.st_mtime_ns>=start)
    raw=regular_bytes(cfg,262144).decode("utf-8","strict")
    for typ,key,expected in (("boolean","MODEL_FREE","true"),
                             ("int","VERSION_CODE","15"),
                             ("String","VERSION_NAME",'"2.5.1"'),
                             ("String","APPLICATION_ID",'"com.shelfpulse.ai"')):
        need(re.findall(rf"public static final {typ} {key} = ([^;]+);",raw)==[expected])
    need("DOWNLOADABLE_ENGINE" not in raw)
    print("SHELFPULSE_MANUAL_CTA_MANUAL_BUILD_CONFIG_PASS")
    # Standard Kotlin Android JVM outputs only; require fresh actual classes,
    # not just a test-suite receipt against an unrelated source or stale output.
    for variant, names in (
        ("debug", ("MainActivity", "NavigationTab", "ManualReviewEntry", "ManualCameraEntry",
                   "ManualEntryGeneration", "ManualReviewEntryKt")),
        ("debugUnitTest", ("ManualReviewEntryTest",)),
    ):
        for name in names:
            compiled=staged/f"app/build/tmp/kotlin-classes/{variant}/com/shelfpulse/ai/ui/{name}.class"
            need(compiled.lstat().st_mtime_ns>=start)
            data=regular_bytes(compiled)
            need(len(data)>8 and data[:4]==b"\xca\xfe\xba\xbe")
    print("SHELFPULSE_MANUAL_CTA_FRESH_KOTLIN_CLASSES_PASS count=7")
    result=staged/"app/build/test-results/testDebugUnitTest"
    need(stat.S_ISDIR(result.lstat().st_mode) and result.resolve(strict=True)==result)
    expected={result/f"TEST-{name}.xml" for name in TESTS}
    need(set(result.glob("TEST-*.xml"))==expected)
    for name,cases in TESTS.items():
        path=result/f"TEST-{name}.xml"
        st=path.lstat()
        need(stat.S_ISREG(st.st_mode) and path.resolve(strict=True)==path and 0<st.st_size<=65536 and st.st_mtime_ns>=start)
        data=regular_bytes(path,65536)
        need(len(data)==st.st_size and b"<!DOCTYPE" not in data and b"<!ENTITY" not in data)
        suite=ET.fromstring(data)
        observed=suite.findall("testcase")
        all_nodes=list(suite.iter())
        need(all(node.tag in {"testsuite","properties","property","testcase","system-out","system-err"} for node in all_nodes))
        need(sum(node.tag=="testsuite" for node in all_nodes)==1 and
             sum(node.tag=="testcase" for node in all_nodes)==len(cases) and
             not any(node.tag in {"failure","error","skipped"} for node in all_nodes))
        need(suite.tag=="testsuite" and suite.attrib.get("name")==name and suite.attrib.get("tests")==str(len(cases)) and
             all(suite.attrib.get(k)=="0" for k in ("failures","errors","skipped")) and
             len(observed)==len(cases) and {c.attrib.get("name") for c in observed}==set(cases) and
             all(c.attrib.get("classname")==name and not list(c) for c in observed))
        for case in cases:
            print("SHELFPULSE_MANUAL_CTA_JVM_TEST_PASS profile="+profile+" "+case)
    need(sum(map(len,TESTS.values()))==11)
    print("SHELFPULSE_MANUAL_CTA_ELEVEN_ACTUAL_JVM_PASS profile="+profile)


if __name__=="__main__":
    need(len(sys.argv) in (2,3,4))
    action=sys.argv[1]
    if action=="primary" and len(sys.argv)==2:
        primary()
    elif action in ("copy","stage") and len(sys.argv)==3:
        stage(sys.argv[2],copy=action=="copy")
    elif action=="report" and len(sys.argv)==4:
        report(sys.argv[2],int(sys.argv[3]))
    else:
        raise RuntimeError("SHELFPULSE_MANUAL_CTA_INVALID_GUARD_ACTION")
