package com.shelfpulse.ai.ui.components

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.util.Log
import androidx.annotation.WorkerThread
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.CancellationException

object ImageImportHelper {
    private const val TAG = "ImageImportHelper"

    /**
     * Worker-only provider I/O and image decoding. Applies the existing EXIF
     * transforms and caps the final longest side; this is not a guarantee of
     * bounded provider latency, encoded bytes, or zero memory pressure.
     */
    @WorkerThread
    fun loadCappedBitmap(context: Context, uri: Uri, maxDimension: Int = 2048): Bitmap? {
        var owned: Bitmap? = null
        try {
            require(maxDimension > 0)
            // 1. Read EXIF Orientation
            var orientation = ExifInterface.ORIENTATION_NORMAL
            context.contentResolver.openInputStream(uri)?.use { stream ->
                val exif = ExifInterface(stream)
                orientation = exif.getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
            }

            // 2. Decode image bounds only
            val boundsOptions = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, boundsOptions)
            }

            val rawW = boundsOptions.outWidth
            val rawH = boundsOptions.outHeight
            if (rawW <= 0 || rawH <= 0) return null

            // 3. Preserve the existing power-of-two sampling policy.
            var inSampleSize = 1
            val maxRawSide = maxOf(rawW, rawH)
            while (inSampleSize <= Int.MAX_VALUE / 2 &&
                maxRawSide.toLong() / (inSampleSize.toLong() * 2) >= maxDimension) {
                inSampleSize *= 2
            }
            val decodeOptions = BitmapFactory.Options().apply {
                this.inSampleSize = inSampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }

            // Assign ownership before the stream closes: if close throws,
            // the decoded photo is still reclaimed by the finally below.
            val sampled = context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, decodeOptions).also { owned = it }
            } ?: return null

            // 4. Apply the existing EXIF transformation matrix
            val matrix = Matrix()
            when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
                ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
                ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            }

            val oriented = if (!matrix.isIdentity) {
                Bitmap.createBitmap(sampled, 0, 0, sampled.width, sampled.height, matrix, true)
                    .also { rotated ->
                        if (rotated !== sampled) {
                            owned = rotated
                            sampled.recycle()
                        }
                    }
            } else sampled

            // 5. Final dimension cap
            val longest = maxOf(oriented.width, oriented.height)
            val result = if (longest > maxDimension) {
                val scale = maxDimension.toFloat() / longest
                val targetW = (oriented.width * scale).toInt().coerceAtLeast(1)
                val targetH = (oriented.height * scale).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(oriented, targetW, targetH, true).also { scaled ->
                    if (scaled !== oriented) {
                        owned = scaled
                        oriented.recycle()
                    }
                }
            } else oriented
            owned = null // transfer only the successful final result
            return result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // No selected URI, path, dimensions or provider exception details.
            Log.w(TAG, "Gallery photo unavailable")
            return null
        } finally {
            owned?.recycle()
        }
    }
}
