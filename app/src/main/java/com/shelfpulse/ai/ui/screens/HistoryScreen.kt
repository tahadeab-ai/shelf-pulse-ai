package com.shelfpulse.ai.ui.screens

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.shelfpulse.ai.R
import com.shelfpulse.ai.data.db.SessionDeletionOutcome
import com.shelfpulse.ai.data.storage.SessionPhotoStore
import com.shelfpulse.ai.data.sync.ConnectorPreset
import com.shelfpulse.ai.data.sync.SyncConfig
import com.shelfpulse.ai.data.sync.SyncPreferences
import com.shelfpulse.ai.data.sync.SyncBinding
import com.shelfpulse.ai.data.sync.SyncPreferenceState
import com.shelfpulse.ai.data.sync.SyncSettingsDraft
import com.shelfpulse.ai.data.sync.SyncSettingsChangedException
import com.shelfpulse.ai.data.sync.SyncStorageUnavailableException
import com.shelfpulse.ai.data.sync.SyncStorageIssue
import com.shelfpulse.ai.data.sync.checkedSyncUrl
import com.shelfpulse.ai.domain.model.InventorySession
import com.shelfpulse.ai.domain.model.MANUAL_SNAP_MODE
import com.shelfpulse.ai.domain.model.UncertainSyncRecipient
import com.shelfpulse.ai.domain.model.totalAuditedUnits
import com.shelfpulse.ai.ui.components.LanguageSwitcherSegmented
import com.shelfpulse.ai.ui.components.LanguageSwitcherTopBarButton
import com.shelfpulse.ai.ui.theme.*
import com.shelfpulse.ai.ui.viewmodel.ExportFormat
import com.shelfpulse.ai.ui.viewmodel.HistoryViewModel
import com.shelfpulse.ai.ui.viewmodel.SessionSyncAdmissionOutcome
import com.shelfpulse.ai.ui.viewmodel.SyncSettingsOutcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.shelfpulse.ai.domain.model.ReportTimeZone
import java.util.TimeZone
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryScreen(
    viewModel: HistoryViewModel,
    modifier: Modifier = Modifier,
    onBackup: (() -> Unit)? = null,
    onUpdates: (() -> Unit)? = null,
    onAppearance: (() -> Unit)? = null,
    zone: TimeZone = TimeZone.getDefault(),
    onTimeZone: (() -> Unit)? = null,
    onModelDownloads: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val palette = currentHistoryPalette()
    val sessions by viewModel.sessions.collectAsState()
    val syncGeneration by SyncPreferences.settingsGeneration.collectAsState()
    val queuedRevisions = sessions.filter { it.syncStatus == "QUEUED" }.map { it.id to it.syncRevision }
    LaunchedEffect(queuedRevisions, syncGeneration) {
        if (queuedRevisions.isNotEmpty()) viewModel.reconcileLocalQueue(context)
    }
    var selectedSessionForExport by remember { mutableStateOf<InventorySession?>(null) }
    var selectedPhotoSessionForViewer by remember { mutableStateOf<InventorySession?>(null) }
    var showIntegrationsSheet by remember { mutableStateOf(false) }
    var pendingSync by remember { mutableStateOf<Pair<InventorySession, SyncBinding>?>(null) }
    var pendingSettlement by remember { mutableStateOf<Pair<InventorySession, UncertainSyncRecipient>?>(null) }
    var settlementNotice by remember { mutableStateOf<Int?>(null) }
    var pendingDelete by remember { mutableStateOf<InventorySession?>(null) }
    var deleteNotice by remember { mutableStateOf<Int?>(null) }
    var syncNotice by remember { mutableStateOf<Int?>(null) }
    val readyNotice = R.string.sync_confirmation_unavailable

    // Keep all history content in one vertical scroll owner. A fixed header
    // can consume the entire viewport at large font scales or in landscape.
    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .background(Color(palette.page.background)),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        item(key = "history-header") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.history_title),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.headlineMedium,
                    color = Color(palette.page.foreground),
                    fontWeight = FontWeight.Bold
                )

                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    LanguageSwitcherTopBarButton(useHistoryPalette = true)

                    IconButton(
                        onClick = { showIntegrationsSheet = true },
                        modifier = Modifier
                            .size(40.dp)
                            .background(Color(palette.surface.background), RoundedCornerShape(10.dp))
                    ) {
                        Icon(
                            imageVector = Icons.Default.Settings,
                            contentDescription = stringResource(R.string.sheet_integrations_title),
                            tint = Color(palette.success.foreground),
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }
        }

        item(key = "inventory-retention") {
            Text(
                text = stringResource(R.string.inventory_local_retention),
                color = Color(palette.mutedText),
                style = MaterialTheme.typography.bodySmall
            )
        }

        if (onBackup != null) {
            item(key = "inventory-backup") {
                OutlinedButton(onClick = onBackup, modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(palette.primaryAction.background)),
                    border = androidx.compose.foundation.BorderStroke(1.dp, Color(palette.controlOutline))) {
                    Text(stringResource(R.string.backup_title))
                }
            }
        }

        if (onAppearance != null) {
            item(key = "app-appearance") {
                OutlinedButton(onClick = onAppearance, modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(palette.primaryAction.background)),
                    border = androidx.compose.foundation.BorderStroke(1.dp, Color(palette.controlOutline))) {
                    Text(stringResource(R.string.appearance_title))
                }
            }
        }

        if (onTimeZone != null) {
            item(key = "report-time-zone") {
                OutlinedButton(onClick = onTimeZone, modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(palette.primaryAction.background)),
                    border = androidx.compose.foundation.BorderStroke(1.dp, Color(palette.controlOutline))) {
                    Text(stringResource(R.string.report_timezone_title))
                }
            }
        }

        if (onModelDownloads != null) {
            item(key = "model-downloads") {
                OutlinedButton(onClick = onModelDownloads, modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(palette.primaryAction.background)),
                    border = androidx.compose.foundation.BorderStroke(1.dp, Color(palette.controlOutline))) {
                    Text(stringResource(R.string.model_download_title))
                }
            }
        }

        if (onUpdates != null) {
            item(key = "app-updates") {
                OutlinedButton(onClick = onUpdates, modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(palette.primaryAction.background)),
                    border = androidx.compose.foundation.BorderStroke(1.dp, Color(palette.controlOutline))) {
                    Text(stringResource(R.string.ota_title))
                }
            }
        }

        if (sessions.isEmpty()) {
            item(key = "inventory-empty") {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Inventory2,
                            contentDescription = null,
                            tint = Color(palette.controlOutline),
                            modifier = Modifier.size(64.dp)
                        )
                        Text(
                            text = stringResource(R.string.txt_no_records),
                            color = Color(palette.mutedText),
                            fontSize = 14.sp
                        )
                    }
                }
            }
        } else {
            item(key = "inventory-summary") {
                StoreSummaryBar(
                    sessions = sessions,
                    onExportAllCsv = { viewModel.exportAndShareAllSessionsCsv(context) }
                )
            }

            items(sessions, key = { it.id }) { session ->
                SessionCard(
                    session = session,
                    zone = zone,
                    onExportClick = { selectedSessionForExport = session },
                    onPhotoClick = { selectedPhotoSessionForViewer = session },
                    onDelete = { pendingDelete = session },
                    onSettleRecipient = { recipient -> pendingSettlement = session to recipient },
                    onSyncClick = {
                        val binding = SyncPreferences(context).captureManualBinding()
                        if (binding == null || session.syncStatus in setOf("SYNCED", "QUEUED", "SENDING")) {
                            syncNotice = readyNotice
                        } else pendingSync = session to binding
                    }
                )
            }
        }
    }

    // These dialogs contain legacy dark controls, image overlays or sync
    // forms. Preserve their entire previous appearance and content color.
    LegacyShelfPulseContent {
    pendingSettlement?.let { (session, recipient) ->
        val unknown = recipient.connectionId == null
        var unknownAcknowledged by remember(session.id, session.syncRevision, recipient) { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { pendingSettlement = null },
            title = { Text(stringResource(R.string.sync_settle_title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(recipient.recipientLabel ?: stringResource(R.string.sync_previous_recipient_unknown))
                    Text(stringResource(R.string.sync_settle_explanation))
                    if (unknown) {
                        Text(stringResource(R.string.sync_settle_unknown_warning))
                        Row(Modifier.toggleable(value = unknownAcknowledged, role = Role.Checkbox,
                            onValueChange = { unknownAcknowledged = it }), verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = unknownAcknowledged, onCheckedChange = null)
                            Text(stringResource(R.string.sync_settle_unknown_ack), Modifier.weight(1f))
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = !unknown || unknownAcknowledged, onClick = {
                    pendingSettlement = null
                    viewModel.settleRecipient(session, recipient, true, unknownAcknowledged) { accepted ->
                        settlementNotice = if (accepted) R.string.sync_settle_recorded else R.string.sync_settle_stale
                    }
                }) { Text(stringResource(R.string.sync_settle_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingSettlement = null }) { Text(stringResource(android.R.string.cancel)) }
            }
        )
    }
    settlementNotice?.let { message ->
        AlertDialog(
            onDismissRequest = { settlementNotice = null },
            title = { Text(stringResource(R.string.sync_settle_title)) },
            text = { Text(stringResource(message)) },
            confirmButton = { TextButton(onClick = { settlementNotice = null }) { Text(stringResource(R.string.btn_close)) } }
        )
    }

    pendingDelete?.let { session ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text(stringResource(R.string.history_delete_session)) },
            text = { Text(stringResource(R.string.inventory_delete_confirmation)) },
            confirmButton = {
                TextButton(onClick = {
                    pendingDelete = null
                    viewModel.deleteSession(session.id) { outcome ->
                        deleteNotice = when (outcome) {
                            SessionDeletionOutcome.PROTECTED -> R.string.inventory_delete_protected
                            SessionDeletionOutcome.MISSING, SessionDeletionOutcome.DELETED -> null
                            null -> R.string.inventory_delete_unverified
                        }
                    }
                }) { Text(stringResource(R.string.history_delete_session)) }
            },
            dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text(stringResource(android.R.string.cancel)) } }
        )
    }

    deleteNotice?.let { message ->
        AlertDialog(
            onDismissRequest = { deleteNotice = null },
            title = { Text(stringResource(R.string.history_delete_session)) },
            text = { Text(stringResource(message)) },
            confirmButton = { TextButton(onClick = { deleteNotice = null }) { Text(stringResource(R.string.btn_close)) } }
        )
    }

    pendingSync?.let { (session, binding) ->
        AlertDialog(
            onDismissRequest = { pendingSync = null },
            title = { Text(stringResource(R.string.sync_confirm_title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.sync_confirm_destination, binding.destination, "${binding.preset.name} #${binding.connectionId.takeLast(8)}"))
                    PreviousDeliveryWarning(session)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingSync = null
                    viewModel.triggerSessionSync(context, session, binding) { accepted ->
                        when (accepted) {
                            SessionSyncAdmissionOutcome.REJECTED -> syncNotice = readyNotice
                            SessionSyncAdmissionOutcome.QUEUED_DISPATCH_PENDING -> syncNotice = R.string.sync_queued_dispatch_pending
                            SessionSyncAdmissionOutcome.QUEUED -> Unit
                        }
                    }
                }) { Text(stringResource(R.string.sync_confirm_send)) }
            },
            dismissButton = { TextButton(onClick = { pendingSync = null }) { Text(stringResource(android.R.string.cancel)) } }
        )
    }
    syncNotice?.let { message ->
        AlertDialog(onDismissRequest = { syncNotice = null }, title = { Text(stringResource(R.string.sync_confirm_title)) },
            text = { Text(stringResource(message)) },
            confirmButton = { TextButton(onClick = { syncNotice = null }) { Text(stringResource(android.R.string.ok)) } })
    }

    // Full-Screen / Dialog Shelf Photo Viewer
    selectedPhotoSessionForViewer?.let { session ->
        var fullPreview by remember(session.id, session.photoPath, zone.id) {
            mutableStateOf<HistoryPhotoPreview>(HistoryPhotoPreview.Loading)
        }
        LaunchedEffect(session.id, session.photoPath, zone.id) {
            fullPreview = loadHistoryPhotoPreview { viewModel.getAnnotatedPhoto(session, zone) }
        }

        AlertDialog(
            onDismissRequest = { selectedPhotoSessionForViewer = null },
            confirmButton = {
                TextButton(onClick = { selectedPhotoSessionForViewer = null }) {
                    Text(text = stringResource(R.string.btn_close), color = Emerald400, fontWeight = FontWeight.Bold)
                }
            },
            title = {
                Text(
                    text = "${session.shelfLocation} (${stringResource(R.string.txt_items_counted, session.totalCount)})",
                    color = Slate100,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                HistoryPhotoPreviewBody(fullPreview)
            },
            containerColor = Slate900,
            shape = RoundedCornerShape(16.dp)
        )
    }

    // Multi-Format Export Bottom Sheet
    selectedSessionForExport?.let { session ->
        ModalBottomSheet(
            onDismissRequest = { selectedSessionForExport = null },
            containerColor = Slate900,
            dragHandle = { BottomSheetDefaults.DragHandle(color = Slate600) }
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp)
                    .padding(bottom = 32.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = stringResource(R.string.sheet_export_title),
                    color = Slate100,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = stringResource(R.string.sheet_export_subtitle),
                    color = Slate400,
                    fontSize = 12.sp
                )

                Spacer(modifier = Modifier.height(4.dp))

                ExportFormatRow(
                    icon = Icons.Default.PictureAsPdf,
                    title = stringResource(R.string.export_pdf_title),
                    description = stringResource(R.string.export_pdf_desc),
                    onClick = {
                        viewModel.exportAndShare(context, session, ExportFormat.PDF)
                        selectedSessionForExport = null
                    }
                )

                ExportFormatRow(
                    icon = Icons.Default.Image,
                    title = stringResource(R.string.export_image_title),
                    description = stringResource(R.string.export_image_desc),
                    onClick = {
                        viewModel.exportAndShare(context, session, ExportFormat.ANNOTATED_IMAGE)
                        selectedSessionForExport = null
                    }
                )

                ExportFormatRow(
                    icon = Icons.Default.TableChart,
                    title = stringResource(R.string.export_csv_title),
                    description = stringResource(R.string.export_csv_desc),
                    onClick = {
                        viewModel.exportAndShare(context, session, ExportFormat.CSV)
                        selectedSessionForExport = null
                    }
                )

                ExportFormatRow(
                    icon = Icons.Default.Code,
                    title = stringResource(R.string.export_json_title),
                    description = stringResource(R.string.export_json_desc),
                    onClick = {
                        viewModel.exportAndShare(context, session, ExportFormat.JSON)
                        selectedSessionForExport = null
                    }
                )
            }
        }
    }

    // ERP & Webhook Integrations Settings Sheet
    if (showIntegrationsSheet) {
        var loaded by remember { mutableStateOf<SyncSettingsDraft?>(null) }
        val generation = syncGeneration
        LaunchedEffect(Unit) { loaded = withContext(Dispatchers.IO) { SyncPreferences(context).openSettingsDraft() } }
        val draft = loaded
        // Drop the parent's retained credential copy as soon as a different
        // settings operation changes generation. Do not silently reload it.
        LaunchedEffect(generation, draft?.generation) {
            if (draft != null && draft.generation != generation) {
                loaded = draft.copy(state = SyncPreferenceState(issue = draft.state.issue))
            }
        }
        if (draft == null) {
            AlertDialog(onDismissRequest = { showIntegrationsSheet = false }, title = { Text(stringResource(R.string.sheet_integrations_title)) },
                text = { CircularProgressIndicator() }, confirmButton = {})
        } else IntegrationsSettingsSheet(
            initialConfig = draft.state.config,
            storageIssue = draft.state.issue,
            draftCurrent = draft.generation == generation,
            onDismiss = { showIntegrationsSheet = false },
            onSave = { config, callback -> viewModel.saveSyncConfig(context, draft.generation, config, callback) },
            onDisconnect = { callback -> viewModel.clearSyncCredentials(context, draft.generation, callback) },
            onFollowUpIssue = { outcome ->
                syncNotice = if (outcome == SyncSettingsOutcome.RECONNECT_BLOCKED) R.string.sync_reconnect_blocked
                else R.string.sync_saved_followup_pending
            },
            onTestConnection = { config, callback -> viewModel.testConnection(context, draft.generation, config, callback) }
        )
    }
    }
}

@Composable
private fun ExportFormatRow(
    icon: ImageVector,
    title: String,
    description: String,
    onClick: () -> Unit
) {
    Surface(
        color = Slate800,
        shape = RoundedCornerShape(12.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, Slate700),
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Surface(
                color = Emerald500.copy(alpha = 0.15f),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.size(40.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = Emerald400,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    color = Slate100,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = description,
                    color = Slate400,
                    fontSize = 11.sp
                )
            }

            Icon(
                imageVector = Icons.Default.ChevronRight,
                contentDescription = null,
                tint = Slate500,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

@Composable
private fun PreviousDeliveryWarning(session: InventorySession) {
    val recipients = session.unresolvedSyncRecipients
    if (recipients.isNotEmpty()) {
        Text(stringResource(R.string.sync_uncertain_warning), color = MaterialTheme.colorScheme.error)
        for (recipient in recipients) {
            Text(stringResource(R.string.sync_previous_recipient,
                recipient.recipientLabel ?: stringResource(R.string.sync_previous_recipient_unknown)))
        }
    }
}

@Composable
private fun SessionCard(
    session: InventorySession,
    onExportClick: () -> Unit,
    onPhotoClick: (InventorySession) -> Unit,
    onDelete: () -> Unit,
    onSyncClick: () -> Unit,
    onSettleRecipient: (UncertainSyncRecipient) -> Unit,
    zone: TimeZone,
    modifier: Modifier = Modifier
) {
    val palette = currentHistoryPalette()
    val dateFormat = ReportTimeZone.formatter("MMM dd, yyyy • HH:mm Z", Locale.getDefault(), zone)
    val formattedDate = dateFormat.format(Date(session.timestamp))
    var showPreviousDelivery by remember(session.id) { mutableStateOf(false) }
    if (showPreviousDelivery) {
        LegacyShelfPulseContent {
        AlertDialog(
            onDismissRequest = { showPreviousDelivery = false },
            title = { Text(stringResource(if (session.unresolvedSyncRecipients.isNotEmpty()) R.string.sync_unresolved_history else R.string.sync_settle_history_title)) },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PreviousDeliveryWarning(session)
                if (session.syncSettlementCount > 0) {
                    Text(stringResource(R.string.sync_settle_history_count, session.syncSettlementCount))
                    session.lastSyncSettlementAt?.let { timestamp ->
                        Text(stringResource(R.string.sync_settle_history_last, dateFormat.format(Date(timestamp))))
                    }
                }
                if (session.syncStatus in setOf("LOCAL_ONLY", "HELD", "FAILED", "UNCERTAIN", "SYNCED")) {
                    for (recipient in session.syncUncertainRecipients) {
                        TextButton(onClick = {
                            showPreviousDelivery = false
                            onSettleRecipient(recipient)
                        }) {
                            Text(stringResource(R.string.sync_settle_recipient,
                                recipient.recipientLabel ?: stringResource(R.string.sync_previous_recipient_unknown)))
                        }
                    }
                }
            } },
            confirmButton = { TextButton(onClick = { showPreviousDelivery = false }) { Text(stringResource(android.R.string.ok)) } }
        )
        }
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = Color(palette.surface.background)),
        shape = RoundedCornerShape(16.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, Color(palette.controlOutline)),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // At large text sizes let the title and status/count take
            // separate lines instead of competing for the same fixed width.
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val compact = stackHistoryContent(maxWidth)
                val heading: @Composable (Modifier) -> Unit = { titleModifier ->
                    Column(modifier = titleModifier) {
                        Text(
                            text = session.shelfLocation,
                            style = MaterialTheme.typography.titleMedium,
                            color = Color(palette.surface.foreground),
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = formattedDate,
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color(palette.mutedText),
                            fontSize = 12.sp
                        )
                    }
                }
                val badges: @Composable () -> Unit = {
                    HistoryBadgeGroup(compact, 6.dp) {
                        // Sync Status Pill
                        val syncTone = palette.historySyncStatus(session.syncStatus)
                        val syncColor = Color(syncTone.foreground)
                        val syncBg = Color(syncTone.container)
                        val syncText = stringResource(when (session.syncStatus) {
                            "SYNCED" -> R.string.sync_status_synced
                            "QUEUED" -> R.string.sync_status_queued
                            "FAILED" -> R.string.sync_status_failed
                            "HELD" -> R.string.sync_status_held
                            "SENDING" -> R.string.sync_status_sending
                            "UNCERTAIN" -> R.string.sync_status_uncertain
                            else -> R.string.sync_status_local
                        })

                        Surface(
                            color = syncBg,
                            shape = RoundedCornerShape(8.dp),
                            border = androidx.compose.foundation.BorderStroke(1.dp, syncColor),
                            modifier = Modifier.clickable { onSyncClick() }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                val syncIcon = when (session.syncStatus) {
                                    "SYNCED" -> Icons.Default.CloudDone
                                    "QUEUED" -> Icons.Default.CloudSync
                                    "FAILED", "UNCERTAIN", "HELD" -> Icons.Default.SyncProblem
                                    "SENDING" -> Icons.Default.CloudSync
                                    else -> Icons.Default.CloudOff
                                }
                                Icon(syncIcon, contentDescription = null, tint = syncColor, modifier = Modifier.size(11.dp))
                                Text(text = syncText, color = syncColor, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }

                        // Count Badge
                        Surface(
                            color = Color(palette.success.container),
                            shape = RoundedCornerShape(12.dp),
                            border = androidx.compose.foundation.BorderStroke(1.dp, Color(palette.success.foreground))
                        ) {
                            val countText = if (session.depthMultiplier > 1) {
                                stringResource(R.string.history_items_with_depth, session.totalCount, session.frontFacings, session.depthMultiplier)
                            } else {
                                stringResource(R.string.txt_items_counted, session.totalCount)
                            }
                            Text(
                                text = countText,
                                color = Color(palette.success.foreground),
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                            )
                        }
                    }
                }
                if (compact) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        heading(Modifier.fillMaxWidth())
                        badges()
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        heading(Modifier.weight(1f))
                        badges()
                    }
                }
            }

            if (session.unresolvedSyncRecipients.isNotEmpty() || session.syncSettlementCount > 0) {
                TextButton(onClick = { showPreviousDelivery = true }) {
                    Text(stringResource(if (session.unresolvedSyncRecipients.isNotEmpty()) R.string.sync_unresolved_history else R.string.sync_settle_history_title), color = Color(if (session.unresolvedSyncRecipients.isNotEmpty()) palette.danger.foreground else palette.mutedText))
                }
            }

            // SKU & Variance Row (if linked)
            if (!session.productName.isNullOrBlank()) {
                Surface(
                    color = Color(palette.raisedSurface.background),
                    shape = RoundedCornerShape(10.dp),
                    border = androidx.compose.foundation.BorderStroke(1.dp, Color(palette.controlOutline)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = session.productName ?: "",
                                color = Color(palette.raisedSurface.foreground),
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            if (!session.barcode.isNullOrBlank()) {
                                Text(
                                    text = session.barcode ?: "",
                                    color = Color(palette.mutedText),
                                    fontSize = 11.sp
                                )
                            }
                        }

                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            // Variance Chip
                            session.variance?.let { variance ->
                                val varianceTone = palette.historyVarianceStatus(variance)
                                val varColor = Color(varianceTone.foreground)
                                val varBg = Color(varianceTone.container)
                                val varText = when {
                                    variance > 0 -> stringResource(R.string.lbl_variance_surplus, variance)
                                    variance < 0 -> stringResource(R.string.lbl_variance_shortage, variance)
                                    else -> stringResource(R.string.lbl_variance_match)
                                }

                                Surface(
                                    color = varBg,
                                    shape = RoundedCornerShape(6.dp),
                                    border = androidx.compose.foundation.BorderStroke(1.dp, varColor)
                                ) {
                                    Text(
                                        text = varText,
                                        color = varColor,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                    )
                                }
                            }

                            // Financial Value
                            session.totalFinancialValue?.let { value ->
                                Text(
                                    text = String.format(Locale.US, "$%.2f", value),
                                    color = Color(palette.info.foreground),
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                }
            }

            // Saved Shelf Photo Thumbnail
            if (!session.photoPath.isNullOrBlank()) {
                var thumbnail by remember(session.photoPath) {
                    mutableStateOf<HistoryPhotoPreview>(HistoryPhotoPreview.Loading)
                }
                LaunchedEffect(session.photoPath) {
                    thumbnail = loadHistoryPhotoPreview {
                        withContext(Dispatchers.IO) {
                            SessionPhotoStore.loadThumbnail(session.photoPath, 320, 180)
                        }
                    }
                }

                (thumbnail as? HistoryPhotoPreview.Ready)?.bitmap?.let { bmp ->
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        border = androidx.compose.foundation.BorderStroke(1.dp, Color(palette.controlOutline)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(130.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .clickable(role = Role.Button) { onPhotoClick(session) }
                    ) {
                        Box(modifier = Modifier.fillMaxSize()) {
                            Image(
                                bitmap = bmp.asImageBitmap(),
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize()
                            )
                            Surface(
                                color = Slate900.copy(alpha = 0.75f),
                                shape = RoundedCornerShape(topStart = 8.dp),
                                modifier = Modifier.align(Alignment.BottomEnd)
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Visibility,
                                        contentDescription = null,
                                        tint = Emerald400,
                                        modifier = Modifier.size(13.dp)
                                    )
                                    Text(
                                        text = stringResource(R.string.view_photo),
                                        color = Slate200,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Medium
                                    )
                                }
                            }
                        }
                    }
                }
                if (thumbnail == HistoryPhotoPreview.Unavailable) {
                    HistoryPhotoUnavailableNotice(Color(palette.mutedText))
                }
            }

            if (session.mode == MANUAL_SNAP_MODE) {
                Text(stringResource(R.string.manual_history_label), color = Color(palette.mutedText),
                    style = MaterialTheme.typography.bodyMedium)
            }

            if (session.operatorNotes.isNotBlank()) {
                Text(
                    text = session.operatorNotes,
                    color = Color(palette.mutedText),
                    fontSize = 13.sp,
                    style = MaterialTheme.typography.bodyMedium
                )
            }

            HorizontalDivider(color = Color(palette.controlOutline))

            // Actions Row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onDelete) {
                    Icon(
                        imageVector = Icons.Default.Delete,
                        contentDescription = stringResource(R.string.history_delete_session),
                        tint = Color(palette.danger.foreground),
                        modifier = Modifier.size(20.dp)
                    )
                }

                Button(
                    onClick = onExportClick,
                    colors = ButtonDefaults.buttonColors(containerColor = Color(palette.secondaryAction.background),
                        contentColor = Color(palette.secondaryAction.foreground)),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Share,
                        contentDescription = null,
                        tint = Color(palette.secondaryAction.foreground),
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.btn_export_share),
                        color = Color(palette.secondaryAction.foreground),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun IntegrationsSettingsSheet(
    initialConfig: SyncConfig,
    storageIssue: SyncStorageIssue?,
    draftCurrent: Boolean,
    onDismiss: () -> Unit,
    onSave: (SyncConfig, (Result<SyncSettingsOutcome>) -> Unit) -> Unit,
    onDisconnect: ((Result<SyncSettingsOutcome>) -> Unit) -> Unit,
    onFollowUpIssue: (SyncSettingsOutcome) -> Unit,
    onTestConnection: (SyncConfig, (Result<String>) -> Unit) -> Unit
) {
    var enabled by remember { mutableStateOf(initialConfig.enabled) }
    var preset by remember { mutableStateOf(initialConfig.preset) }
    var endpointUrl by remember { mutableStateOf(initialConfig.endpointUrl) }
    var bearerToken by remember { mutableStateOf(initialConfig.bearerToken) }
    var autoSyncOnSave by remember { mutableStateOf(initialConfig.autoSyncOnSave) }

    var isTesting by remember { mutableStateOf(false) }
    var testResultMsg by remember { mutableStateOf<String?>(null) }
    var testResultIsSuccess by remember { mutableStateOf(false) }
    var isSaving by remember { mutableStateOf(false) }
    var saveError by remember { mutableStateOf<Int?>(null) }
    var confirmDisconnect by remember { mutableStateOf(false) }
    var currentIssue by remember(storageIssue) { mutableStateOf(storageIssue) }

    LaunchedEffect(draftCurrent) {
        if (!draftCurrent) {
            bearerToken = ""
            endpointUrl = ""
            enabled = false
            confirmDisconnect = false
            testResultMsg = null
        }
    }

    fun completeMutation(result: Result<SyncSettingsOutcome>, failureMessage: Int) {
        isSaving = false
        result.fold(
            onSuccess = { outcome ->
                onDismiss()
                if (outcome != SyncSettingsOutcome.COMPLETE) onFollowUpIssue(outcome)
            },
            onFailure = { error ->
                if (error is SyncStorageUnavailableException) currentIssue = SyncStorageIssue.UNAVAILABLE
                saveError = if (error is SyncSettingsChangedException) R.string.sync_settings_changed else failureMessage
            }
        )
    }

    if (confirmDisconnect && draftCurrent) {
        AlertDialog(onDismissRequest = { confirmDisconnect = false },
            title = { Text(stringResource(R.string.sync_disconnect)) },
            text = { Text(stringResource(R.string.sync_disconnect_confirm)) },
            confirmButton = { TextButton(onClick = {
                confirmDisconnect = false; isSaving = true; saveError = null
                onDisconnect { result -> completeMutation(result, R.string.sync_disconnect_failed) }
            }) { Text(stringResource(R.string.sync_disconnect)) } },
            dismissButton = { TextButton(onClick = { confirmDisconnect = false }) { Text(stringResource(android.R.string.cancel)) } })
    }
    val sheetState = rememberModalBottomSheetState(
        confirmValueChange = { value -> value != SheetValue.Hidden || !isSaving }
    )
    ModalBottomSheet(
        sheetState = sheetState,
        onDismissRequest = { if (!isSaving) onDismiss() },
        containerColor = Slate900,
        dragHandle = { BottomSheetDefaults.DragHandle(color = Slate600) }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .padding(bottom = 36.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(
                text = stringResource(R.string.sheet_integrations_title),
                color = Slate100,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = stringResource(R.string.sheet_integrations_subtitle),
                color = Slate400,
                fontSize = 12.sp
            )

            if (!draftCurrent) {
                Text(stringResource(R.string.sync_settings_changed), color = Amber400)
                TextButton(onClick = onDismiss, enabled = !isSaving && !isTesting) {
                    Text(stringResource(R.string.btn_close))
                }
            }
            when (currentIssue) {
                SyncStorageIssue.REAUTH_REQUIRED -> Text(stringResource(R.string.sync_reauthenticate), color = Amber400)
                SyncStorageIssue.UNAVAILABLE -> Text(stringResource(R.string.sync_storage_error), color = Rose500)
                null -> Unit
            }
            saveError?.let { Text(stringResource(it), color = Rose500) }
            // Language Switcher (Arabic / English)
            LanguageSwitcherSegmented()

            HorizontalDivider(color = Slate800)

            // Enable Sync Switch
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.lbl_enable_sync),
                    color = Slate200,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Switch(
                    checked = enabled,
                    onCheckedChange = { enabled = it },
                    enabled = draftCurrent && currentIssue != SyncStorageIssue.UNAVAILABLE && !isSaving,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Emerald400,
                        checkedTrackColor = Emerald500.copy(alpha = 0.5f)
                    )
                )
            }

            if (enabled && draftCurrent) {
                // Preset Selector
                Text(
                    text = stringResource(R.string.lbl_preset),
                    color = Slate300,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    ConnectorPreset.entries.forEach { p ->
                        val isSelected = preset == p
                        Surface(
                            color = if (isSelected) Slate800 else Slate900,
                            shape = RoundedCornerShape(8.dp),
                            border = androidx.compose.foundation.BorderStroke(
                                1.dp,
                                if (isSelected) Emerald500 else Slate700
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { preset = p }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                RadioButton(
                                    selected = isSelected,
                                    onClick = { preset = p },
                                    colors = RadioButtonDefaults.colors(selectedColor = Emerald500)
                                )
                                val presetLabel = when (p) {
                                    ConnectorPreset.GENERIC_WEBHOOK -> stringResource(R.string.preset_generic_webhook)
                                    ConnectorPreset.INVENTREE_REST -> stringResource(R.string.preset_inventree)
                                    ConnectorPreset.ERPNEXT_STOCK_RECONCILIATION -> stringResource(R.string.preset_erpnext)
                                }
                                Text(text = presetLabel, color = if (isSelected) Slate100 else Slate400, fontSize = 12.sp)
                            }
                        }
                    }
                }

                // Endpoint URL
                OutlinedTextField(
                    value = endpointUrl,
                    onValueChange = { endpointUrl = it },
                    label = { Text(stringResource(R.string.lbl_endpoint_url)) },
                    placeholder = { Text(stringResource(R.string.hint_endpoint_url)) },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Emerald500,
                        unfocusedBorderColor = Slate600,
                        focusedTextColor = Slate100,
                        unfocusedTextColor = Slate100
                    ),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                // Bearer Token
                OutlinedTextField(
                    value = bearerToken,
                    onValueChange = { bearerToken = it },
                    visualTransformation = PasswordVisualTransformation(),
                    label = { Text(stringResource(R.string.lbl_bearer_token)) },
                    placeholder = { Text(stringResource(R.string.hint_bearer_token)) },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Emerald500,
                        unfocusedBorderColor = Slate600,
                        focusedTextColor = Slate100,
                        unfocusedTextColor = Slate100
                    ),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                // Auto-sync Toggle
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.lbl_auto_sync),
                        color = Slate300,
                        fontSize = 13.sp
                    )
                    Switch(
                        checked = autoSyncOnSave,
                        onCheckedChange = { autoSyncOnSave = it },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Emerald400,
                            checkedTrackColor = Emerald500.copy(alpha = 0.5f)
                        )
                    )
                }

                // Test Connection Button & Status
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            isTesting = true
                            testResultMsg = null
                            val currentConfig = SyncConfig(
                                enabled = enabled,
                                preset = preset,
                                endpointUrl = endpointUrl,
                                bearerToken = bearerToken,
                                autoSyncOnSave = autoSyncOnSave
                            )
                            onTestConnection(currentConfig) { res ->
                                isTesting = false
                                if (res.exceptionOrNull() is SyncStorageUnavailableException) currentIssue = SyncStorageIssue.UNAVAILABLE
                                testResultIsSuccess = res.isSuccess
                                testResultMsg = if (res.isSuccess) {
                                    res.getOrNull() ?: "Success"
                                } else {
                                    res.exceptionOrNull()?.message ?: "Failed"
                                }
                            }
                        },
                        enabled = draftCurrent && currentIssue != SyncStorageIssue.UNAVAILABLE && !isTesting && !isSaving,
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Emerald400),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        if (isTesting) {
                            CircularProgressIndicator(color = Emerald400, modifier = Modifier.size(16.dp))
                        } else {
                            Icon(Icons.Default.CloudQueue, contentDescription = null, modifier = Modifier.size(16.dp))
                        }
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(text = stringResource(R.string.btn_test_connection), fontSize = 12.sp)
                    }

                    testResultMsg?.let { msg ->
                        Text(
                            text = msg,
                            color = if (testResultIsSuccess) Emerald400 else Rose500,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }

            // Save Configuration Button
            Button(
                onClick = {
                    val config = SyncConfig(
                        enabled = enabled,
                        preset = preset,
                        endpointUrl = endpointUrl,
                        bearerToken = bearerToken,
                        autoSyncOnSave = autoSyncOnSave
                    )
                    if (config.enabled && runCatching { checkedSyncUrl(config.endpointUrl, debugLoopback = false) }.isFailure) {
                        saveError = R.string.sync_https_required
                    } else {
                        isSaving = true; saveError = null
                        onSave(config) { result -> completeMutation(result, R.string.sync_storage_error) }
                    }
                },
                enabled = draftCurrent && !isSaving && !isTesting && currentIssue != SyncStorageIssue.UNAVAILABLE,
                colors = ButtonDefaults.buttonColors(containerColor = Emerald500),
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = stringResource(R.string.btn_save_config),
                    color = Slate900,
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp
                )
            }
            OutlinedButton(onClick = { confirmDisconnect = true }, enabled = draftCurrent && !isSaving && !isTesting, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.sync_disconnect))
            }
        }
    }
}

@Composable
private fun StoreSummaryBar(
    sessions: List<InventorySession>,
    onExportAllCsv: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = currentHistoryPalette()
    val totalUnits = remember(sessions) { totalAuditedUnits(sessions) }
    val totalFinancialValue = remember(sessions) {
        sessions.mapNotNull { it.totalFinancialValue }.sum()
    }
    val hasPricing = remember(sessions) {
        sessions.any { it.unitPrice != null && it.unitPrice > 0.0 }
    }

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = Color(palette.surface.background)),
        border = CardDefaults.outlinedCardBorder().copy(brush = androidx.compose.ui.graphics.SolidColor(Color(palette.controlOutline)))
    ) {
        BoxWithConstraints(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp)
        ) {
            val compact = stackHistoryContent(maxWidth)
            val metrics: @Composable () -> Unit = {
                HistoryBadgeGroup(compact, 10.dp) {
                    // Sessions
                    Column {
                        Text(
                            text = "${sessions.size}",
                            color = Color(palette.surface.foreground),
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp
                        )
                        Text(
                            text = stringResource(R.string.lbl_sessions_count),
                            color = Color(palette.mutedText),
                            fontSize = 10.sp
                        )
                    }

                    if (!compact) Box(
                        modifier = Modifier
                            .width(1.dp)
                            .height(20.dp)
                            .background(Color(palette.controlOutline))
                    )

                    // Total Units
                    Column {
                        Text(
                            text = String.format(Locale.US, "%,d", totalUnits),
                            color = Color(palette.success.foreground),
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp
                        )
                        Text(
                            text = stringResource(R.string.txt_units),
                            color = Color(palette.mutedText),
                            fontSize = 10.sp
                        )
                    }

                    if (hasPricing) {
                        if (!compact) Box(
                            modifier = Modifier
                                .width(1.dp)
                                .height(20.dp)
                                .background(Color(palette.controlOutline))
                        )

                        // Total Value
                        Column {
                            Text(
                                text = String.format(Locale.US, "$%,.2f", totalFinancialValue),
                                color = Color(palette.warning.foreground),
                                fontWeight = FontWeight.Bold,
                                fontSize = 15.sp
                            )
                            Text(
                                text = stringResource(R.string.lbl_total_value),
                                color = Color(palette.mutedText),
                                fontSize = 10.sp
                            )
                        }
                    }
                }
            }
            val export: @Composable () -> Unit = {
                FilledTonalButton(
                    onClick = onExportAllCsv,
                    shape = RoundedCornerShape(8.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = Color(palette.success.container),
                        contentColor = Color(palette.success.foreground)
                    ),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.FileDownload,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = stringResource(R.string.btn_export_all_csv),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
            if (compact) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    metrics()
                    export()
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    metrics()
                    export()
                }
            }
        }
    }
}

// Below this width enlarged labels can otherwise consume the title or CSV
// button's space. The ordinary-size and wide-screen layouts remain horizontal.
private val HistoryCompactBreakpoint = 480.dp
private const val HistoryLargeFontScale = 1.5f

@Composable
private fun stackHistoryContent(width: Dp): Boolean =
    LocalDensity.current.fontScale >= HistoryLargeFontScale && width < HistoryCompactBreakpoint

/** Preserve horizontal badges/metrics at ordinary sizes; stack without clipping at large text. */
@Composable
private fun HistoryBadgeGroup(compact: Boolean, spacing: Dp, content: @Composable () -> Unit) {
    if (compact) {
        Column(verticalArrangement = Arrangement.spacedBy(spacing)) { content() }
    } else {
        Row(horizontalArrangement = Arrangement.spacedBy(spacing), verticalAlignment = Alignment.CenterVertically) { content() }
    }
}
