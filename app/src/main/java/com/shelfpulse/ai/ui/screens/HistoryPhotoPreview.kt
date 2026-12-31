package com.shelfpulse.ai.ui.screens

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.shelfpulse.ai.R
import com.shelfpulse.ai.ui.theme.Emerald500
import com.shelfpulse.ai.ui.theme.Slate200
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal sealed interface HistoryPhotoPreview {
    object Loading : HistoryPhotoPreview
    object Unavailable : HistoryPhotoPreview
    data class Ready(val bitmap: Bitmap) : HistoryPhotoPreview
}

/** A completed null/failed read is not still loading. This boundary protects
 * the UI from decode, record-read or annotation failures without claiming
 * missing evidence as valid or swallowing lifecycle cancellation. */
internal suspend fun loadHistoryPhotoPreview(load: suspend () -> Bitmap?): HistoryPhotoPreview =
    try {
        currentCoroutineContext().ensureActive()
        val bitmap = load()
        currentCoroutineContext().ensureActive()
        if (bitmap == null) HistoryPhotoPreview.Unavailable else HistoryPhotoPreview.Ready(bitmap)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        HistoryPhotoPreview.Unavailable
    }

@Composable
internal fun HistoryPhotoUnavailableNotice(color: Color) {
    Text(
        text = stringResource(R.string.history_photo_unavailable),
        color = color,
        style = MaterialTheme.typography.bodyMedium
    )
}

@Composable
internal fun HistoryPhotoPreviewBody(preview: HistoryPhotoPreview) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 200.dp, max = 450.dp),
        contentAlignment = Alignment.Center
    ) {
        when (preview) {
            HistoryPhotoPreview.Loading -> CircularProgressIndicator(color = Emerald500)
            HistoryPhotoPreview.Unavailable -> HistoryPhotoUnavailableNotice(Slate200)
            is HistoryPhotoPreview.Ready -> Image(
                bitmap = preview.bitmap.asImageBitmap(),
                contentDescription = stringResource(R.string.dialog_view_photo),
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
            )
        }
    }
}
