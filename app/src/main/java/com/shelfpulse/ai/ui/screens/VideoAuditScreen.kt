package com.shelfpulse.ai.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.shelfpulse.ai.R
import com.shelfpulse.ai.data.sync.SyncAuditWorker
import com.shelfpulse.ai.data.sync.SyncPreferences
import com.shelfpulse.ai.ui.components.BarcodeScanSheet
import com.shelfpulse.ai.ui.components.CompactDepthStepper
import com.shelfpulse.ai.ui.components.InteractiveBoundingBoxCanvas
import com.shelfpulse.ai.ui.components.TelemetryChip
import com.shelfpulse.ai.ui.theme.*
import com.shelfpulse.ai.ui.viewmodel.VideoAuditStatus
import com.shelfpulse.ai.ui.viewmodel.VideoAuditViewModel

@Composable
fun VideoAuditScreen(
    viewModel: VideoAuditViewModel,
    modifier: Modifier = Modifier,
    allowNewScan: Boolean = true
) {
    val palette = currentAdaptivePalette()
    val context = LocalContext.current
    val appContext = context.applicationContext
    val uiState by viewModel.uiState.collectAsState()
    val savingDrafts by viewModel.savingDrafts.collectAsState()
    val isSavingDraft = uiState.generation in savingDrafts

    var showBarcodeSheet by remember { mutableStateOf(false) }
    var showSaveDialog by remember(uiState.generation) { mutableStateOf(false) }
    var shelfInput by remember { mutableStateOf("") }
    var notesInput by remember { mutableStateOf("") }

    val screenLifetime = remember { CameraScreenLifetime() }
    DisposableEffect(Unit) { onDispose { screenLifetime.close() } }
    val videoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        val epoch = viewModel.consumePicker()
        if (uri != null && epoch == null) {
            android.widget.Toast.makeText(context, R.string.picker_selection_expired, android.widget.Toast.LENGTH_SHORT).show()
        }
        if (uri != null && allowNewScan && screenLifetime.active && epoch != null) {
            viewModel.setVideoUri(context, uri, epoch)
        }
    }
    fun launchVideoPicker() {
        if (!allowNewScan || !screenLifetime.active) return
        if (!viewModel.beginPicker()) return
        try {
            videoPickerLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
        } catch (_: RuntimeException) {
            viewModel.cancelPicker()
            android.widget.Toast.makeText(context, R.string.picker_selection_expired, android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color(palette.page.background))
    ) {
        if (uiState.videoUri == null) {
            // Empty State: Select Video
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Surface(
                    color = Color(palette.surface.background),
                    shape = RoundedCornerShape(24.dp),
                    border = BorderStroke(1.5.dp, Color(palette.controlOutline)),
                    modifier = Modifier.padding(8.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Movie,
                            contentDescription = null,
                            tint = Color(palette.success.foreground),
                            modifier = Modifier.size(64.dp)
                        )
                        Text(
                            text = stringResource(R.string.video_audit_title),
                            color = Color(palette.surface.foreground),
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = stringResource(R.string.txt_select_video_prompt),
                            color = Color(palette.mutedText),
                            fontSize = 14.sp,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center
                        )
                        Button(
                            onClick = { launchVideoPicker() },
                            enabled = allowNewScan,
                            colors = ButtonDefaults.buttonColors(containerColor = Color(palette.primaryAction.background),
                                contentColor = Color(palette.primaryAction.foreground),
                                disabledContainerColor = Color(palette.raisedSurface.background),
                                disabledContentColor = Color(palette.mutedText)),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(Icons.Default.Upload, contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.btn_import_video),
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }
        } else {
            // Video Loaded Viewport & Audit Controls
            BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                // Keep the established full viewport on spacious screens. On
                // short/narrow windows or enlarged text, give controls their
                // own scrollable region rather than covering/clipping them.
                val viewportHeight = maxHeight
                val compact = maxWidth < 420.dp || viewportHeight < 420.dp ||
                    LocalDensity.current.fontScale >= 1.3f
                // Only the dedicated compact panel adapts. Spacious controls overlay video and remain dark.
                val panel = if (compact) palette else ShelfPulseThemeFoundation.dark
                val preview: @Composable () -> Unit = {
                    LegacyShelfPulseContent {
                    Box(Modifier.fillMaxSize().background(Slate900)) {
                        val previewBitmap = uiState.currentPreviewBitmap
                        if (previewBitmap != null) {
                            Image(
                                bitmap = previewBitmap.asImageBitmap(),
                                contentDescription = null,
                                modifier = Modifier.fillMaxSize(),
                                contentScale = ContentScale.Fit
                            )

                            InteractiveBoundingBoxCanvas(
                                detections = uiState.currentDetections,
                                frameWidth = previewBitmap.width,
                                frameHeight = previewBitmap.height,
                                isInteractive = false,
                                showLabels = true,
                                onTapBox = {},
                                onTapEmptyArea = { _, _ -> },
                                modifier = Modifier.fillMaxSize()
                            )
                        } else {
                            Box(
                                modifier = Modifier.fillMaxSize(),
                                contentAlignment = Alignment.Center
                            ) {
                                if (compact) {
                                    Icon(Icons.Default.Movie, contentDescription = null, tint = Slate600,
                                        modifier = Modifier.size(32.dp))
                                } else Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Movie,
                                        contentDescription = null,
                                        tint = Slate600,
                                        modifier = Modifier.size(48.dp)
                                    )
                                    Text(
                                        text = stringResource(R.string.txt_video_ready),
                                        color = Slate300,
                                        fontSize = 16.sp,
                                        fontWeight = FontWeight.Medium
                                    )
                                    Text(
                                        text = String.format(
                                            java.util.Locale.US,
                                            stringResource(R.string.txt_video_duration),
                                            uiState.videoDurationMs / 1000f,
                                            uiState.totalFrames
                                        ),
                                        color = Slate500,
                                        fontSize = 13.sp
                                    )
                                }
                            }
                        }
                    }
                }
                    }
                val countBadge: @Composable () -> Unit = {
                    // Unique Products Tracked Badge
                    Surface(
                        color = Color(panel.success.container),
                        shape = RoundedCornerShape(20.dp),
                        border = BorderStroke(1.5.dp, Color(panel.success.foreground))
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = if (uiState.canSave) "${uiState.frontFacings}" else "—",
                                color = Color(panel.success.foreground),
                                fontSize = 20.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = stringResource(R.string.txt_unique_products),
                                color = Color(panel.success.foreground),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                }
                val depthControl: @Composable () -> Unit = {
                    // Compact Depth Stepper
                    CompactDepthStepper(
                        depth = uiState.depthMultiplier,
                        onDepthChange = { viewModel.setDepthMultiplier(it) },
                        useAdaptivePalette = compact
                    )
                }
                val liveBadge: @Composable () -> Unit = {
                    // Live Frame Detections Badge
                    Surface(
                        color = Color(panel.info.container),
                        shape = RoundedCornerShape(16.dp),
                        border = BorderStroke(1.dp, Color(panel.info.foreground))
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = "${uiState.currentDetections.size}",
                                color = Color(panel.info.foreground),
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = stringResource(R.string.txt_live_frame, uiState.currentDetections.size),
                                color = Color(panel.info.foreground),
                                fontSize = 11.sp
                            )
                        }
                    }
                }
                val resolutionControl: @Composable () -> Unit = {
                    // Resolution Toggle Button [320px Fast | 640px HD]
                    Surface(
                        color = Color(if (uiState.targetResolution == 640) panel.success.container else panel.surface.background),
                        shape = RoundedCornerShape(16.dp),
                        border = BorderStroke(
                            1.dp,
                            Color(panel.controlOutline)
                        ),
                        modifier = Modifier.clickable(enabled = allowNewScan && !uiState.isAuditing) {
                            if (allowNewScan && !uiState.isAuditing) {
                                viewModel.toggleResolution()
                            }
                        }
                    ) {
                        Text(
                            text = if (uiState.targetResolution == 640) stringResource(R.string.res_640_hd) else stringResource(R.string.res_320_fast),
                            color = Color(if (uiState.targetResolution == 640) panel.success.foreground else panel.surface.foreground),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                        )
                    }
                }
                val skuControl: @Composable () -> Unit = {
                    if (uiState.linkedBarcode != null) {
                        Surface(
                            color = Color(panel.surface.background),
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, Color(panel.controlOutline)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                verticalAlignment = Alignment.Top,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Row(
                                    modifier = Modifier.weight(1f)
                                        .heightIn(min = 48.dp)
                                        .clickable { showBarcodeSheet = true }
                                        .padding(vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Icon(Icons.Default.QrCode, contentDescription = null,
                                        tint = Color(panel.success.foreground), modifier = Modifier.size(16.dp))
                                    Text(
                                        text = "${uiState.linkedProductName ?: uiState.linkedBarcode} (${uiState.linkedBarcode})",
                                        color = Color(panel.success.foreground),
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                                // Reserve a separate, non-shrinking target. Its semantics
                                // must not be merged into the edit/link action's parent.
                                IconButton(
                                    onClick = { viewModel.clearLinkedProduct() },
                                    modifier = Modifier.size(48.dp)
                                ) {
                                    Icon(Icons.Default.Close,
                                        contentDescription = stringResource(R.string.scan_clear_linked_sku),
                                        tint = Color(panel.mutedText), modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                    } else {
                        OutlinedButton(
                            onClick = { showBarcodeSheet = true },
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.outlinedButtonColors(containerColor = Color(panel.page.background), contentColor = Color(panel.page.foreground)),
                            border = BorderStroke(1.dp, Color(panel.controlOutline)),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.heightIn(min = 48.dp)
                        ) {
                            Icon(Icons.Default.QrCodeScanner, contentDescription = null,
                                tint = Color(panel.info.foreground), modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(text = stringResource(R.string.btn_link_barcode_sku),
                                fontSize = 12.sp, color = Color(panel.page.foreground))
                        }
                    }
                }
                val statusHud: @Composable () -> Unit = {
                    // Linear Frame Progress Bar
                    if (uiState.totalFrames > 0) {
                        val progress = if (uiState.totalFrames > 0) {
                            uiState.currentFrame.toFloat() / uiState.totalFrames.toFloat()
                        } else 0f

                        Column(
                            modifier = Modifier
                                .fillMaxWidth(0.85f)
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color(panel.surface.background))
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            // Keep the unfilled track distinct from both the fill and its
                            // surrounding surface. The outline defines the full progress extent;
                            // the numeric sample label remains the non-color progress cue.
                            Box(
                                Modifier.fillMaxWidth()
                                    .border(1.dp, Color(panel.controlOutline), RoundedCornerShape(4.dp))
                                    .padding(1.dp)
                            ) {
                                LinearProgressIndicator(
                                    progress = { progress.coerceIn(0f, 1f) },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(6.dp)
                                        .clip(RoundedCornerShape(3.dp)),
                                    color = Color(panel.primaryAction.background),
                                    trackColor = Color(panel.raisedSurface.background)
                                )
                            }
                            Text(
                                text = stringResource(R.string.video_audit_sample_progress, uiState.currentFrame, uiState.totalFrames),
                                color = Color(panel.mutedText),
                                fontSize = 11.sp
                            )
                        }
                    }

                    val statusText = when (uiState.auditStatus) {
                        VideoAuditStatus.LOADING -> R.string.video_audit_loading
                        VideoAuditStatus.PARTIAL -> R.string.video_audit_partial
                        VideoAuditStatus.FAILED -> R.string.video_audit_failed
                        VideoAuditStatus.CANCELLED -> R.string.video_audit_cancelled
                        else -> null
                    }
                    statusText?.let {
                        val status = when (uiState.auditStatus) {
                            VideoAuditStatus.FAILED -> panel.danger
                            VideoAuditStatus.CANCELLED, VideoAuditStatus.PARTIAL -> panel.warning
                            else -> panel.info
                        }
                        Text(text = stringResource(it), color = Color(status.foreground), fontSize = 12.sp,
                            modifier = Modifier.background(Color(status.container), RoundedCornerShape(8.dp)).padding(6.dp))
                    }

                    if (uiState.isAuditing) {
                        LegacyShelfPulseContent { TelemetryChip(telemetry = uiState.telemetry) }
                    }
                    if (uiState.committedEarlierSnapshot || uiState.saveFailed) {
                        Text(
                            text = stringResource(if (uiState.saveFailed) R.string.review_save_failed else R.string.review_previous_snapshot_warning),
                            color = Color(if (uiState.saveFailed) panel.danger.foreground else panel.warning.foreground),
                            modifier = Modifier.fillMaxWidth().background(Color(if (uiState.saveFailed) panel.danger.container else panel.warning.container))
                                .padding(horizontal = 16.dp, vertical = 6.dp),
                            fontSize = 12.sp
                        )
                    }
                }
                val actionButtons: @Composable (Modifier) -> Unit = { buttonModifier ->
                    if (uiState.isAuditing) {
                        Button(
                            onClick = { viewModel.cancelAudit() },
                            colors = ButtonDefaults.buttonColors(containerColor = Color(panel.danger.container),
                                contentColor = Color(panel.danger.foreground)),
                            shape = RoundedCornerShape(12.dp),
                            modifier = buttonModifier
                        ) {
                            Icon(Icons.Default.Stop, contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.btn_cancel_audit),
                                fontWeight = FontWeight.Bold
                            )
                        }
                    } else {
                        // Change Video Button
                        OutlinedButton(
                            onClick = { launchVideoPicker() },
                            enabled = allowNewScan,
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(panel.page.foreground),
                                disabledContentColor = Color(panel.mutedText)),
                            border = BorderStroke(1.dp, Color(panel.controlOutline)),
                            shape = RoundedCornerShape(12.dp),
                            modifier = buttonModifier
                        ) {
                            Icon(Icons.Default.Movie, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(text = stringResource(R.string.btn_import_video), fontSize = 13.sp)
                        }

                        if (!uiState.canSave) {
                            // Start Audit Button
                            Button(
                                onClick = { viewModel.startAudit(context) },
                                enabled = allowNewScan && uiState.canStart,
                                colors = ButtonDefaults.buttonColors(containerColor = Color(panel.primaryAction.background),
                                    contentColor = Color(panel.primaryAction.foreground),
                                    disabledContainerColor = Color(panel.raisedSurface.background),
                                    disabledContentColor = Color(panel.mutedText)),
                                shape = RoundedCornerShape(12.dp),
                                modifier = buttonModifier
                            ) {
                                Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(20.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = stringResource(R.string.btn_start_audit),
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp
                                )
                            }
                        } else {
                            // Save Completed Audit Button
                            Button(
                                onClick = { showSaveDialog = true },
                                enabled = uiState.canCommitReview && !isSavingDraft,
                                colors = ButtonDefaults.buttonColors(containerColor = Color(panel.primaryAction.background),
                                    contentColor = Color(panel.primaryAction.foreground),
                                    disabledContainerColor = Color(panel.raisedSurface.background),
                                    disabledContentColor = Color(panel.mutedText)),
                                shape = RoundedCornerShape(12.dp),
                                modifier = buttonModifier
                            ) {
                                Icon(Icons.Default.Save, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = stringResource(when {
                                    uiState.committedEarlierSnapshot -> R.string.review_previous_snapshot_saved
                                    uiState.lastSavedSessionId != null -> R.string.review_already_saved
                                    else -> R.string.btn_save_session
                                }),
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp
                                )
                            }
                        }
                    }
                }
                val compactControls: @Composable (Modifier) -> Unit = { panelModifier ->
                    Column(panelModifier.background(Color(panel.page.background))) {
                        Column(
                            modifier = Modifier.weight(1f).fillMaxWidth()
                                .verticalScroll(rememberScrollState())
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            skuControl()
                            if (!uiState.isAuditing) actionButtons(Modifier.fillMaxWidth())
                            if (uiState.currentPreviewBitmap == null) {
                                Text(stringResource(R.string.txt_video_ready), color = Color(panel.page.foreground),
                                    fontSize = 16.sp, fontWeight = FontWeight.Medium)
                                Text(String.format(java.util.Locale.US,
                                    stringResource(R.string.txt_video_duration),
                                    uiState.videoDurationMs / 1000f, uiState.totalFrames),
                                    color = Color(panel.mutedText), fontSize = 13.sp)
                            }
                            countBadge()
                            depthControl()
                            liveBadge()
                            resolutionControl()
                            statusHud()
                        }
                        // Keep the existing urgent Cancel control pinned rather
                        // than letting scrolling hide it during native work.
                        if (uiState.isAuditing) {
                            Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
                                actionButtons(Modifier.fillMaxWidth())
                            }
                        }
                    }
                }
                if (compact) {
                    if (maxHeight < 300.dp && maxWidth >= 480.dp) {
                        Row(Modifier.fillMaxSize()) {
                            Box(Modifier.weight(0.35f).fillMaxHeight()) {
                                preview()
                            }
                            compactControls(Modifier.weight(0.65f).fillMaxHeight())
                        }
                    } else {
                        Column(Modifier.fillMaxSize()) {
                            // Image and overlay always share this FIT viewport.
                            // Controls never overlap it, even with enlarged text.
                            Box(Modifier.fillMaxWidth().height(viewportHeight * 0.25f)) {
                                preview()
                            }
                            compactControls(Modifier.weight(1f).fillMaxWidth())
                        }
                    }
                } else {
                    LegacyShelfPulseContent {
                    preview()
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(16.dp)
                            .align(Alignment.TopCenter),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            countBadge()
                            depthControl()
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                liveBadge()
                                resolutionControl()
                            }
                        }
                        skuControl()
                        statusHud()
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().align(Alignment.BottomCenter)
                            .background(Slate900.copy(alpha = 0.95f)).padding(16.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        actionButtons(Modifier.weight(1f))
                    }
                    }
                }
            }
        }

        // Save and SKU dialogs retain their original dark theme.
        LegacyShelfPulseContent {
        if (showSaveDialog && uiState.canSave) {
            AlertDialog(
                onDismissRequest = { showSaveDialog = false },
                containerColor = Slate800,
                title = {
                    Text(
                        text = stringResource(R.string.dialog_session_title),
                        color = Slate100,
                        fontWeight = FontWeight.Bold
                    )
                },
                text = {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        // SKU & Variance Details (if SKU is linked)
                        if (uiState.linkedBarcode != null) {
                            Surface(
                                color = Slate900,
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(1.dp, Emerald500.copy(alpha = 0.5f)),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(
                                    modifier = Modifier.padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Text(
                                        text = uiState.linkedProductName ?: uiState.linkedBarcode!!,
                                        color = Emerald400,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 13.sp
                                    )
                                    Text(
                                        text = "${stringResource(R.string.lbl_barcode_sku)}: ${uiState.linkedBarcode}",
                                        color = Slate400,
                                        fontSize = 11.sp
                                    )
                                    uiState.linkedExpectedStock?.let { expected ->
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween
                                        ) {
                                            Text(
                                                text = "${stringResource(R.string.lbl_expected_stock)}: $expected",
                                                color = Slate300,
                                                fontSize = 11.sp
                                            )
                                            uiState.variance?.let { v ->
                                                val (varText, varColor) = when {
                                                    v > 0 -> stringResource(R.string.lbl_variance_surplus, v) to Emerald400
                                                    v < 0 -> stringResource(R.string.lbl_variance_shortage, v) to Rose500
                                                    else -> stringResource(R.string.lbl_variance_match) to Emerald400
                                                }
                                                Text(
                                                    text = varText,
                                                    color = varColor,
                                                    fontWeight = FontWeight.Bold,
                                                    fontSize = 11.sp
                                                )
                                            }
                                        }
                                    }
                                    uiState.totalFinancialValue?.let { value ->
                                        Text(
                                            text = "${stringResource(R.string.lbl_total_value)}: $${String.format(java.util.Locale.US, "%.2f", value)}",
                                            color = Cyan400,
                                            fontWeight = FontWeight.SemiBold,
                                            fontSize = 11.sp
                                        )
                                    }
                                }
                            }
                        }

                        // Shelf Depth Multiplier Stepper & Total Units Summary
                        Surface(
                            color = Slate900,
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, Slate700),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = stringResource(R.string.lbl_shelf_depth),
                                        color = Slate300,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    CompactDepthStepper(
                                        depth = uiState.depthMultiplier,
                                        onDepthChange = { viewModel.setDepthMultiplier(it) }
                                    )
                                }
                                val summaryText = if (uiState.depthMultiplier > 1) {
                                    stringResource(
                                        R.string.calc_summary,
                                        uiState.frontFacings,
                                        uiState.depthMultiplier,
                                        uiState.totalCountWithDepth
                                    )
                                } else {
                                    stringResource(R.string.txt_total_units_simple, uiState.frontFacings)
                                }
                                Text(
                                    text = summaryText,
                                    color = Emerald400,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }

                        OutlinedTextField(
                            value = shelfInput,
                            onValueChange = { shelfInput = it },
                            label = { Text(stringResource(R.string.lbl_shelf_aisle)) },
                            placeholder = { Text(stringResource(R.string.hint_shelf_aisle)) },
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = Emerald500,
                                unfocusedBorderColor = Slate600,
                                focusedTextColor = Slate100,
                                unfocusedTextColor = Slate100
                            ),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )

                        OutlinedTextField(
                            value = notesInput,
                            onValueChange = { notesInput = it },
                            label = { Text(stringResource(R.string.lbl_notes)) },
                            placeholder = { Text(stringResource(R.string.hint_notes)) },
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = Emerald500,
                                unfocusedBorderColor = Slate600,
                                focusedTextColor = Slate100,
                                unfocusedTextColor = Slate100
                            ),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                },
                confirmButton = {
                    Button(
                        onClick = {
                            val syncAdmission = SyncPreferences(context).captureAutoSave()
                            val initialStatus = syncAdmission.status

                            val accepted = viewModel.saveSession(
                                shelfLocation = shelfInput,
                                notes = notesInput,
                                initialSyncStatus = initialStatus,
                                syncConnectionId = syncAdmission.connectionId,
                                syncRecipientLabel = syncAdmission.recipientLabel,
                                context = appContext
                            ) {
                                if (initialStatus == "QUEUED") {
                                    SyncAuditWorker.enqueueOneTimeSync(appContext)
                                }

                            }
                            if (accepted) showSaveDialog = false
                        },
                        enabled = uiState.canCommitReview && !isSavingDraft,
                        colors = ButtonDefaults.buttonColors(containerColor = Emerald500)
                    ) {
                        Text(text = stringResource(R.string.btn_save), color = Slate900)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showSaveDialog = false }) {
                        Text(text = stringResource(R.string.btn_cancel), color = Slate400)
                    }
                }
            )
        }

        // Barcode / SKU Scan & Lookup Sheet
        if (showBarcodeSheet) {
            BarcodeScanSheet(
                initialBarcode = uiState.linkedBarcode,
                initialProductName = uiState.linkedProductName,
                initialExpectedStock = uiState.linkedExpectedStock,
                initialUnitPrice = uiState.linkedUnitPrice,
                onDismiss = { showBarcodeSheet = false },
                onConfirm = { barcode, productName, brand, stock, price ->
                    viewModel.linkSku(barcode, productName, brand, stock, price)
                    showBarcodeSheet = false
                }
            )
        }
        }
    }
}
