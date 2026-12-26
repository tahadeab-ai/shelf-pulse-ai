package com.shelfpulse.ai.data.storage

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.UUID

object SessionPhotoStore {
    private const val TAG = "SessionPhotoStore"
    private const val DIR_NAME = "session_photos"
    private const val MAX_SIDE_PX = 1280
    private const val JPEG_QUALITY = 85

    fun getPhotoFile(context: Context, sessionId: Long): File {
        val dir = File(context.filesDir, DIR_NAME).apply {
            if (!exists()) {
                mkdirs()
            }
        }
        return File(dir, "session_${sessionId}.jpg")
    }

    fun savePhoto(context: Context, sessionId: Long, bitmap: Bitmap): String? {
        return try {
            val file = getPhotoFile(context, sessionId)
            val scaledBitmap = scaleBitmapDown(bitmap, MAX_SIDE_PX)
            FileOutputStream(file).use { out ->
                scaledBitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
                out.flush()
            }
            if (scaledBitmap != bitmap) {
                scaledBitmap.recycle()
            }
            file.absolutePath
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save session photo for session $sessionId", e)
            null
        }
    }

    /**
     * Manual evidence is required. Stage checked image bytes before the Room
     * transaction; never overwrite an existing session photo. Caller holds
     * the inventory snapshot fence until commit or cleanup.
     */
    internal fun stageManualPhoto(context: Context, bitmap: Bitmap): File {
        val dir = File(context.filesDir, DIR_NAME)
        if (!dir.exists() && !dir.mkdir()) throw IOException("Cannot create evidence directory")
        if (!Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) throw IOException("Invalid evidence directory")
        val staged = File(dir, "manual-stage-${UUID.randomUUID()}.jpg")
        if (!staged.createNewFile()) throw IOException("Cannot reserve evidence file")
        var complete = false
        try {
            val scaled = scaleBitmapDown(bitmap, MAX_SIDE_PX)
            try {
                FileOutputStream(staged).use { out ->
                    if (!scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)) {
                        throw IOException("Evidence encoding failed")
                    }
                    out.flush()
                    out.fd.sync()
                }
                val decoded = BitmapFactory.decodeFile(staged.absolutePath)
                    ?: throw IOException("Evidence verification failed")
                try {
                    if (decoded.width != scaled.width || decoded.height != scaled.height ||
                        staged.length() <= 0L) throw IOException("Invalid evidence image")
                } finally {
                    decoded.recycle()
                }
            } finally {
                if (scaled !== bitmap) scaled.recycle()
            }
            complete = true
            return staged
        } finally {
            if (!complete) staged.delete()
        }
    }

    internal fun promoteManualPhoto(staged: File, sessionId: Long): File {
        require(sessionId > 0)
        val finalFile = File(requireNotNull(staged.parentFile), "session_${sessionId}.jpg")
        // No REPLACE_EXISTING: never destroy earlier or uncertain evidence.
        Files.move(staged.toPath(), finalFile.toPath())
        return finalFile
    }

    internal fun syncManualPhotoDirectory(photo: File) {
        val parent = requireNotNull(photo.parentFile)
        check(Files.isDirectory(parent.toPath(), LinkOption.NOFOLLOW_LINKS))
        // Android's public OsConstants does not expose O_DIRECTORY.
        val directory = android.system.Os.open(parent.absolutePath, android.system.OsConstants.O_RDONLY, 0)
        try { android.system.Os.fsync(directory) }
        finally { android.system.Os.close(directory) }
    }

    fun loadPhoto(photoPath: String?): Bitmap? {
        if (photoPath.isNullOrBlank()) return null
        val file = File(photoPath)
        if (!file.exists() || !file.canRead()) return null
        return try {
            BitmapFactory.decodeFile(photoPath)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load session photo from $photoPath", e)
            null
        }
    }

    fun loadPhoto(context: Context, sessionId: Long): Bitmap? {
        val file = getPhotoFile(context, sessionId)
        if (file.exists()) {
            return loadPhoto(file.absolutePath)
        }
        return null
    }

    fun loadThumbnail(photoPath: String?, targetWidth: Int = 160, targetHeight: Int = 160): Bitmap? {
        if (photoPath.isNullOrBlank()) return null
        val file = File(photoPath)
        if (!file.exists() || !file.canRead()) return null

        return try {
            val boundsOptions = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            BitmapFactory.decodeFile(photoPath, boundsOptions)

            var sampleSize = 1
            val origWidth = boundsOptions.outWidth
            val origHeight = boundsOptions.outHeight
            if (origWidth > targetWidth || origHeight > targetHeight) {
                val halfWidth = origWidth / 2
                val halfHeight = origHeight / 2
                while ((halfWidth / sampleSize) >= targetWidth && (halfHeight / sampleSize) >= targetHeight) {
                    sampleSize *= 2
                }
            }

            val decodeOptions = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            BitmapFactory.decodeFile(photoPath, decodeOptions)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load thumbnail from $photoPath", e)
            null
        }
    }

    fun deletePhoto(context: Context, sessionId: Long): Boolean {
        return try {
            val file = getPhotoFile(context, sessionId)
            if (file.exists()) file.delete() else false
        } catch (e: Exception) {
            Log.e(TAG, "Failed to delete photo for session $sessionId", e)
            false
        }
    }

    fun deletePhoto(photoPath: String?): Boolean {
        if (photoPath.isNullOrBlank()) return false
        return try {
            val file = File(photoPath)
            if (file.exists()) file.delete() else false
        } catch (e: Exception) {
            Log.e(TAG, "Failed to delete photo at $photoPath", e)
            false
        }
    }

    private fun scaleBitmapDown(src: Bitmap, maxSide: Int): Bitmap {
        val w = src.width
        val h = src.height
        if (w <= maxSide && h <= maxSide) {
            return src
        }
        val ratio = minOf(maxSide.toFloat() / w.toFloat(), maxSide.toFloat() / h.toFloat())
        val targetW = (w * ratio).toInt().coerceAtLeast(1)
        val targetH = (h * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, targetW, targetH, true)
    }
}
