package com.shelfpulse.ai

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.shelfpulse.ai.data.export.AnnotatedShareCache
import com.shelfpulse.ai.data.export.AnnotatedShareCacheFullException
import com.shelfpulse.ai.data.export.ExportManager
import com.shelfpulse.ai.data.export.MissingProofPhotoException
import com.shelfpulse.ai.domain.model.InventorySession
import com.shelfpulse.ai.domain.model.MANUAL_SNAP_MODE
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.FileTime

/** Disposable offline emulator: actual JPEG/URI and cache filesystem, no real share recipient. */
@RunWith(AndroidJUnit4::class)
class AnnotatedShareCacheFixtureTest {
    @Test fun actualPrivateJpegRetentionAndCap(): Unit = runBlocking(Dispatchers.IO) {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as ShelfPulseApplication
        check(BuildConfig.MODEL_FREE && app.packageName == "com.shelfpulse.ai.emulator")
        check(Build.VERSION.SDK_INT == 35 && Build.SUPPORTED_ABIS.first() == "x86_64")
        val network = requireNotNull(app.getSystemService(ConnectivityManager::class.java))
        fun offline(): Boolean {
            val active = network.activeNetwork ?: return true
            return network.getNetworkCapabilities(active)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) != true
        }
        withTimeout(30_000) { while (!offline()) delay(50) }

        val cache = app.cacheDir
        val exports = File(cache, "exports")
        if (!exports.isDirectory) check(exports.mkdirs() || exports.isDirectory)
        check(exports.listFiles()!!.isEmpty()) // workflow clears only its disposable app
        val original = File(app.filesDir, "annotated-cache-fixture-original.jpg")
        val corrupt = File(app.filesDir, "annotated-cache-fixture-corrupt.jpg")
        val csv = File(exports, "annotated-cache-fixture.csv")
        val pdf = File(exports, "annotated-cache-fixture.pdf")
        val copies = mutableListOf<AnnotatedShareCache.Owned<Uri>>()
        val bitmap = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).apply {
            drawColor(Color.WHITE)
            drawRect(40f, 50f, 130f, 200f, Paint().apply { color = Color.BLUE })
            drawRect(170f, 50f, 260f, 200f, Paint().apply { color = Color.RED })
        }
        check(original.createNewFile() && corrupt.createNewFile() && csv.createNewFile() && pdf.createNewFile())
        try {
            original.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it)) }
            val originalBytes = original.readBytes()
            corrupt.writeText("not a JPEG")
            csv.writeText("fixture csv")
            pdf.writeText("fixture pdf")
            val now = System.currentTimeMillis()
            check(csv.setLastModified(now - AnnotatedShareCache.TTL_MS - 60_000))
            check(pdf.setLastModified(now - AnnotatedShareCache.TTL_MS - 60_000))
            val session = InventorySession(id = 777001L, totalCount = 2, shelfLocation = "Fixture",
                mode = MANUAL_SNAP_MODE, photoPath = original.absolutePath)
            fun newShare(): AnnotatedShareCache.Owned<Uri> =
                ExportManager.createAnnotatedImageShare(app, null, session, emptyList()).also { copies.add(it) }
            fun path(uri: Uri): File {
                check(uri.scheme == "content" && uri.authority == "${app.packageName}.fileprovider")
                val name = requireNotNull(uri.lastPathSegment)
                check(name.startsWith("shelfpulse_session_777001_proof_") && name.endsWith(".jpg") &&
                    File(name).name == name)
                return File(exports, name)
            }
            fun verifyJpeg(uri: Uri): ByteArray {
                val file = path(uri)
                check(file.isFile && app.contentResolver.getType(uri) == "image/jpeg")
                val bytes = requireNotNull(app.contentResolver.openInputStream(uri)).use { it.readBytes() }
                check(bytes.size > 3 && bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte())
                check(bytes.contentEquals(file.readBytes()))
                val decoded = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
                try { check(decoded.width == 320 && decoded.height == 240) } finally { decoded.recycle() }
                return bytes
            }
            val first = newShare()
            val second = newShare()
            check(first.value != second.value && path(first.value) != path(second.value))
            verifyJpeg(first.value)
            val secondBytes = verifyJpeg(second.value)
            Log.i("ShelfPulseCacheQA", "SHELFPULSE_CACHE_ACTUAL_JPEG_URI_VERIFIED")

            // Simulate explicit, definite chooser rejection at precisely the owned
            // handoff cleanup boundary. No chooser or external recipient is started.
            first.reclaimAfterLaunchFailure()
            first.reclaimAfterLaunchFailure()
            check(!path(first.value).exists() && secondBytes.contentEquals(verifyJpeg(second.value)))
            Log.i("ShelfPulseCacheQA", "SHELFPULSE_CACHE_EXACT_FAILURE_RECLAIM_VERIFIED")

            val secondPath = path(second.value)
            Files.setLastModifiedTime(secondPath.toPath(), FileTime.fromMillis(now - AnnotatedShareCache.TTL_MS - 60_000))
            AnnotatedShareCache.pruneExpired(cache, now)
            check(!secondPath.exists() && csv.readText() == "fixture csv" && pdf.readText() == "fixture pdf")
            check(originalBytes.contentEquals(original.readBytes()))
            Log.i("ShelfPulseCacheQA", "SHELFPULSE_CACHE_EXPIRED_ONLY_ORIGINAL_UNCHANGED")

            // Exercise the production default count threshold with genuine JPEG/URI
            // derivatives, not a simulated count. Expired and failed prior copies
            // have already been removed, and all newly created shares are young.
            val active = List(AnnotatedShareCache.MAX_FILES) { newShare() }
            check(active.map { it.value }.toSet().size == AnnotatedShareCache.MAX_FILES)
            val activeFiles = active.map { path(it.value) }
            val before = activeFiles.associate { it.name to it.length() }
            check(activeFiles.all { it.isFile && it.length() > 0L })
            check(runCatching {
                ExportManager.createAnnotatedImageShare(app, null, session, emptyList())
            }.exceptionOrNull() is AnnotatedShareCacheFullException)
            check(activeFiles.all { it.isFile && it.length() == before[it.name] })
            check(exports.listFiles()!!.count { it.name.startsWith("shelfpulse_session_777001_proof_") } ==
                AnnotatedShareCache.MAX_FILES)
            active.forEach { it.reclaimAfterLaunchFailure() }
            check(activeFiles.none { it.exists() })
            Log.i("ShelfPulseCacheQA", "SHELFPULSE_CACHE_REAL_COUNT_CAP_NO_EVICTION")

            // Same actual Android filesystem and Bitmap.compress, smaller explicit
            // byte budget so a large allocation or 64 MiB upload is unnecessary.
            var published = false
            val tinyBudget = AnnotatedShareCache.Policy(maxBytes = 16, maxFiles = 2)
            check(runCatching {
                AnnotatedShareCache.create(cache, session.id, policy = tinyBudget,
                    encode = { out -> check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)) },
                    publish = { published = true; it })
            }.exceptionOrNull() is AnnotatedShareCacheFullException)
            check(!published && exports.listFiles()!!.toSet() == setOf(csv, pdf))
            Log.i("ShelfPulseCacheQA", "SHELFPULSE_CACHE_REAL_BYTE_ADMISSION_VERIFIED")

            val missing = session.copy(photoPath = null)
            val unreadable = session.copy(photoPath = corrupt.absolutePath)
            for (invalid in listOf(missing, unreadable)) {
                check(runCatching {
                    ExportManager.createAnnotatedImageShare(app, null, invalid, emptyList())
                }.exceptionOrNull() is MissingProofPhotoException)
            }
            check(exports.listFiles()!!.toSet() == setOf(csv, pdf))
            check(originalBytes.contentEquals(original.readBytes()) && offline())
            Log.i("ShelfPulseCacheQA", "SHELFPULSE_CACHE_MISSING_CORRUPT_NO_SUBSTITUTION")
        } finally {
            copies.forEach { it.reclaimAfterLaunchFailure() }
            // All fixture files here are synthetic and owned by this single cleared test installation.
            listOf(original, corrupt, csv, pdf).forEach { it.delete() }
            bitmap.recycle()
        }
    }
}
