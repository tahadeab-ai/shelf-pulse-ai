package com.shelfpulse.ai.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.shelfpulse.ai.R
import com.shelfpulse.ai.ui.viewmodel.LiveScanViewModel
import com.shelfpulse.ai.ui.theme.LegacyShelfPulseContent
import com.shelfpulse.ai.ui.theme.currentAdaptivePalette

/** Read-only review, with no camera binding or native tracker work. */
@Composable
internal fun RetiredLiveScanScreen(
    viewModel: LiveScanViewModel,
    recovering: Boolean,
    canRecover: Boolean = true,
    videoTrackerBusy: Boolean = false
) {
    val palette = currentAdaptivePalette()
    val state by viewModel.uiState.collectAsState()
    val saving by viewModel.saving.collectAsState()
    val failed by viewModel.saveFailed.collectAsState()
    var showSave by rememberSaveable { mutableStateOf(false) }
    var shelf by rememberSaveable { mutableStateOf("") }
    var notes by rememberSaveable { mutableStateOf("") }
    val canSave = viewModel.canSaveRetiredTally(state)
    Box(Modifier.fillMaxSize().background(Color(palette.page.background)), contentAlignment = Alignment.Center) {
        Column(
            Modifier.padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(stringResource(if (state.isDetachedReview) R.string.live_model_retired else R.string.live_owner_retired),
                color = Color(palette.page.foreground))
            if (videoTrackerBusy) Text(stringResource(R.string.live_video_tracker_busy), color = Color(palette.warning.foreground),
                modifier = Modifier.background(Color(palette.warning.container), RoundedCornerShape(8.dp)).padding(8.dp))
            if (canSave) {
                Text(stringResource(R.string.live_retired_tally, state.frontFacings, state.totalCountWithDepth),
                    color = Color(palette.success.foreground), modifier = Modifier.background(Color(palette.success.container), RoundedCornerShape(8.dp)).padding(8.dp))
                Button(enabled = !saving && !recovering, onClick = { showSave = true },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(palette.primaryAction.background), contentColor = Color(palette.primaryAction.foreground),
                        disabledContainerColor = Color(palette.raisedSurface.background), disabledContentColor = Color(palette.mutedText))) {
                    Text(stringResource(R.string.live_save_local))
                }
            } else if (state.isSaved) {
                Text(stringResource(R.string.live_retired_saved), color = Color(palette.success.foreground),
                    modifier = Modifier.background(Color(palette.success.container), RoundedCornerShape(8.dp)).padding(8.dp))
            }
            if (failed) Text(stringResource(R.string.live_save_failed), color = Color(palette.danger.foreground),
                modifier = Modifier.background(Color(palette.danger.container), RoundedCornerShape(8.dp)).padding(8.dp))
            Button(enabled = canRecover && !recovering && !saving, onClick = { viewModel.recoverRetiredOwner() },
                colors = ButtonDefaults.buttonColors(containerColor = Color(palette.primaryAction.background), contentColor = Color(palette.primaryAction.foreground),
                    disabledContainerColor = Color(palette.raisedSurface.background), disabledContentColor = Color(palette.mutedText))) {
                Text(stringResource(R.string.btn_reset_counter))
            }
        }
    }
    LaunchedEffect(canSave) { if (!canSave) showSave = false }
    if (showSave && canSave) {
        LegacyShelfPulseContent {
        AlertDialog(
            onDismissRequest = { if (!saving) showSave = false },
            title = { Text(stringResource(R.string.live_save_local)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.live_retired_tally, state.frontFacings, state.totalCountWithDepth))
                    val productName = state.linkedProductName
                    val barcode = state.linkedBarcode
                    if (productName != null && barcode != null) {
                        Text(stringResource(R.string.live_retired_historical_sku, productName, barcode))
                    }
                    OutlinedTextField(shelf, { shelf = it }, enabled = !saving, label = { Text(stringResource(R.string.lbl_shelf_aisle)) }, singleLine = true)
                    OutlinedTextField(notes, { notes = it }, enabled = !saving, label = { Text(stringResource(R.string.lbl_notes)) })
                    if (failed) Text(stringResource(R.string.live_save_failed), color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = {
                Button(enabled = !saving && !recovering, onClick = { viewModel.saveRetiredSession(shelf, notes) }) {
                    Text(stringResource(R.string.btn_save))
                }
            },
            dismissButton = {
                TextButton(enabled = !saving, onClick = { showSave = false }) { Text(stringResource(R.string.btn_cancel)) }
            }
        )
        }
    }
}
