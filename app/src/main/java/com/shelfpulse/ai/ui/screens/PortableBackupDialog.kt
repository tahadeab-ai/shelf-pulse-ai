package com.shelfpulse.ai.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.shelfpulse.ai.R
import com.shelfpulse.ai.data.backup.BackupCapacityKind
import com.shelfpulse.ai.ui.viewmodel.*

@Composable
internal fun PortableBackupDialog(owner: PortableBackupViewModel, visible: Boolean, onClose: () -> Unit) {
    val state by owner.state.collectAsState()
    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) {
        owner.exportPickerResult(it)
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        owner.importPickerResult(it)
    }
    if (!visible) return
    // Intentionally not saveable, and cleared when leaving the input phase.
    var passphrase by remember(state.phase) { mutableStateOf("") }
    var repeat by remember(state.phase) { mutableStateOf("") }
    val canClose = state.phase == BackupPhase.IDLE
    AlertDialog(
        onDismissRequest = { if (canClose) onClose() },
        title = { Text(stringResource(R.string.backup_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.backup_description))
                state.counts?.let {
                    Text(stringResource(R.string.backup_counts, it.sessions, it.records, it.catalog, it.photos))
                }
                if (state.notice != BackupNotice.NONE) {
                    Text(stringResource(when (state.notice) {
                        BackupNotice.PREPARE_FAILED -> R.string.backup_prepare_failed
                        BackupNotice.CAPACITY_LIMIT -> R.string.backup_capacity_failed
                        BackupNotice.WRITE_UNVERIFIED -> R.string.backup_write_unverified
                        BackupNotice.WRITE_CANCELLED -> R.string.backup_write_cancelled
                        BackupNotice.IMPORT_FAILED -> R.string.backup_import_failed
                        BackupNotice.RESTORE_UNCERTAIN -> R.string.backup_restore_uncertain
                        BackupNotice.CANCELLED -> R.string.backup_cancelled
                        BackupNotice.CLEANUP_WARNING -> R.string.backup_cleanup_warning
                        BackupNotice.EXPORT_VERIFIED -> R.string.backup_export_verified
                        BackupNotice.RESTORE_COMPLETE -> R.string.backup_restore_complete
                        BackupNotice.NONE -> R.string.backup_description
                    }))
                }
                state.capacityLimit?.let { limit ->
                    val detail = when (limit.kind) {
                        BackupCapacityKind.SESSIONS -> R.string.backup_limit_sessions
                        BackupCapacityKind.RECORDS -> R.string.backup_limit_records
                        BackupCapacityKind.CATALOG -> R.string.backup_limit_catalog
                        BackupCapacityKind.METADATA_BYTES -> R.string.backup_limit_metadata
                        BackupCapacityKind.PATH_BYTES -> R.string.backup_limit_paths
                        BackupCapacityKind.OVERSIZED_ROWS -> R.string.backup_limit_fields
                        BackupCapacityKind.PHOTO_BYTES -> R.string.backup_limit_photo
                        BackupCapacityKind.TOTAL_PHOTO_BYTES -> R.string.backup_limit_total_photos
                        BackupCapacityKind.PRIVATE_STORAGE_BYTES -> R.string.backup_limit_storage
                    }
                    Text(stringResource(detail, limit.measured, limit.maximum),
                        color = MaterialTheme.colorScheme.error)
                    if (limit.kind == BackupCapacityKind.PRIVATE_STORAGE_BYTES)
                        Text(stringResource(R.string.backup_capacity_free_space))
                    else Text(stringResource(R.string.backup_capacity_keep_inventory))
                }
                if (state.cleanupWarning && state.notice != BackupNotice.CLEANUP_WARNING) {
                    Text(stringResource(R.string.backup_cleanup_warning))
                }
                when (state.phase) {
                    BackupPhase.IDLE -> {
                        Text(stringResource(R.string.backup_passphrase_hint))
                        BackupPassword(passphrase, { passphrase = it }, R.string.backup_passphrase)
                        BackupPassword(repeat, { repeat = it }, R.string.backup_repeat_passphrase)
                        Button(
                            enabled = state.notice != BackupNotice.CLEANUP_WARNING && passphrase.length in 12..256 && passphrase == repeat,
                            onClick = {
                                val secret = passphrase.toCharArray()
                                passphrase = ""; repeat = ""
                                owner.prepareExport(secret)
                            }
                        ) { Text(stringResource(R.string.backup_prepare_export)) }
                        OutlinedButton(enabled = state.notice != BackupNotice.CLEANUP_WARNING, onClick = {
                            passphrase = ""; repeat = ""
                            if (owner.requestImportPicker()) {
                                try { open.launch(arrayOf("*/*")) }
                                catch (_: Exception) { owner.importPickerResult(null) }
                            }
                        }) { Text(stringResource(R.string.backup_open_archive)) }
                    }
                    BackupPhase.IMPORT_PASSWORD -> {
                        Text(stringResource(R.string.backup_passphrase_hint))
                        BackupPassword(passphrase, { passphrase = it }, R.string.backup_passphrase)
                        Button(enabled = passphrase.length in 12..256, onClick = {
                            val secret = passphrase.toCharArray()
                            passphrase = ""
                            owner.prepareImport(secret)
                        }) { Text(stringResource(R.string.backup_authenticate)) }
                    }
                    BackupPhase.EXPORT_READY -> {
                        Text(stringResource(R.string.backup_ready_export))
                        Button(onClick = {
                            if (owner.requestExportPicker()) {
                                try { create.launch("shelfpulse-inventory.spia") }
                                catch (_: Exception) { owner.exportPickerResult(null) }
                            }
                        }) { Text(stringResource(R.string.backup_save_new)) }
                    }
                    BackupPhase.RESTORE_READY -> {
                        Text(stringResource(R.string.backup_restore_confirmation))
                        Button(onClick = owner::confirmRestore) { Text(stringResource(R.string.backup_confirm_restore)) }
                    }
                    BackupPhase.COMPLETE -> Unit
                    else -> {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(stringResource(R.string.backup_working))
                    }
                }
            }
        },
        confirmButton = {
            if (canClose) TextButton(onClick = { passphrase = ""; repeat = ""; onClose() }) {
                Text(stringResource(R.string.backup_close))
            } else if (state.phase in setOf(BackupPhase.EXPORT_PREPARING, BackupPhase.EXPORT_WRITING, BackupPhase.IMPORT_PREPARING, BackupPhase.RESTORING)) {
                TextButton(onClick = { owner.cancelWork() }) { Text(stringResource(R.string.backup_cancel_work)) }
            } else if (state.phase in setOf(BackupPhase.EXPORT_READY, BackupPhase.IMPORT_PASSWORD, BackupPhase.RESTORE_READY, BackupPhase.COMPLETE)) {
                TextButton(onClick = {
                    passphrase = ""; repeat = ""; owner.discard()
                }) { Text(stringResource(if (state.phase == BackupPhase.COMPLETE) R.string.backup_done else R.string.backup_discard)) }
            }
        }
    )
}

@Composable
private fun BackupPassword(value: String, onValueChange: (String) -> Unit, label: Int) {
    OutlinedTextField(
        value = value,
        onValueChange = { if (it.length <= 256) onValueChange(it) },
        label = { Text(stringResource(label)) },
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        modifier = Modifier.fillMaxWidth()
    )
}
