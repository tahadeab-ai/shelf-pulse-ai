package com.shelfpulse.ai.ui.screens

import android.app.Activity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.shelfpulse.ai.R
import com.shelfpulse.ai.update.AppUpdater
import com.shelfpulse.ai.update.AppUpdater.Phase

private val otaBusyPhases = setOf(Phase.CHECKING, Phase.DOWNLOADING, Phase.VERIFYING)

internal fun otaCanReleaseSelection(status: AppUpdater.Status): Boolean =
    status.cached && status.handedOff && status.phase !in otaBusyPhases && status.phase != Phase.CLEANUP_FAILED

internal fun otaCanRetryRetained(status: AppUpdater.Status): Boolean =
    !status.cached && status.phase !in otaBusyPhases && status.phase != Phase.CLEANUP_FAILED

internal enum class OtaInstallControl { OPEN_INSTALLER, OPEN_SETTINGS, VERIFY_AGAIN }

internal fun otaInstallControls(status: AppUpdater.Status): List<OtaInstallControl> = when {
    status.phase in otaBusyPhases || status.phase == Phase.CLEANUP_FAILED -> emptyList()
    status.phase == Phase.INSTALL_READY -> listOf(OtaInstallControl.OPEN_INSTALLER, OtaInstallControl.VERIFY_AGAIN)
    status.phase == Phase.PERMISSION -> listOf(OtaInstallControl.OPEN_SETTINGS, OtaInstallControl.VERIFY_AGAIN)
    status.cached -> listOf(OtaInstallControl.VERIFY_AGAIN)
    else -> emptyList()
}

@Composable
internal fun UpdateDialog(updater: AppUpdater, activity: Activity, visible: Boolean, onClose: () -> Unit) {
    if (!visible) return
    val status by updater.state.collectAsState()
    val phase = status.phase
    val autoCheck by updater.autoCheckEnabled.collectAsState()
    val busy = phase in otaBusyPhases
    val installControls = otaInstallControls(status)
    Dialog(onDismissRequest = { if (!busy) onClose() },
        properties = DialogProperties(dismissOnBackPress = !busy, dismissOnClickOutside = !busy)) {
        Surface(shape = MaterialTheme.shapes.extraLarge, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(20.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.ota_title), style = MaterialTheme.typography.titleLarge)
                Text(stringResource(R.string.ota_description))
                Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Text(stringResource(R.string.ota_auto_check), modifier = Modifier.weight(1f))
                    Switch(checked = autoCheck, enabled = !busy, onCheckedChange = updater::setAutoCheckEnabled)
                }
                Text(stringResource(when (phase) {
                    Phase.IDLE -> R.string.ota_idle
                    Phase.CHECKING -> R.string.ota_checking
                    Phase.CURRENT -> R.string.ota_current
                    Phase.AVAILABLE -> R.string.ota_available
                    Phase.DOWNLOADING -> R.string.ota_downloading
                    Phase.READY -> R.string.ota_ready
                    Phase.VERIFYING -> R.string.ota_verifying
                    Phase.PERMISSION -> R.string.ota_permission
                    Phase.INSTALL_READY -> R.string.ota_install_ready
                    Phase.INSTALLER_OPENED -> R.string.ota_installer_opened
                    Phase.INSTALLER_UNAVAILABLE -> R.string.ota_installer_unavailable
                    Phase.RETAINED_UNAVAILABLE -> R.string.ota_retained_unavailable
                    Phase.PROTECTED -> if (status.cached) R.string.ota_handoff_protected else R.string.ota_cache_limit_recovery
                    Phase.CLEANUP_FAILED -> R.string.ota_cleanup_failed
                    Phase.CANCELLED -> R.string.ota_cancelled
                    Phase.WIFI_REQUIRED -> R.string.ota_wifi_required
                    Phase.NO_FEED -> R.string.ota_no_feed
                    Phase.INVALID -> R.string.ota_invalid
                    Phase.FAILED -> R.string.ota_failed
                }))
                if (status.retainedSelection) Text(stringResource(R.string.ota_retained_selected))
                status.release?.let {
                    Text(stringResource(R.string.ota_release_details, it.versionName, it.sizeBytes))
                    Text(it.changelog, style = MaterialTheme.typography.bodySmall)
                }
                if (phase == Phase.DOWNLOADING)
                    Text(stringResource(R.string.ota_progress, status.progress))
                if (busy) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    OutlinedButton(onClick = updater::cancel, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.ota_cancel))
                    }
                } else {
                    if (status.handedOff) Text(stringResource(R.string.ota_handoff_protected))
                    when {
                        phase == Phase.CLEANUP_FAILED -> Unit
                        installControls.isNotEmpty() -> installControls.forEachIndexed { index, control ->
                            val label = when (control) {
                                OtaInstallControl.OPEN_INSTALLER -> R.string.ota_open_installer
                                OtaInstallControl.OPEN_SETTINGS -> R.string.ota_open_settings
                                OtaInstallControl.VERIFY_AGAIN -> R.string.ota_verify_again
                            }
                            val onClick: () -> Unit = when (control) {
                                OtaInstallControl.OPEN_INSTALLER -> { { updater.openInstaller(activity) } }
                                OtaInstallControl.OPEN_SETTINGS -> { { updater.openPermissionSettings(activity) } }
                                OtaInstallControl.VERIFY_AGAIN -> { { updater.prepareInstall(activity) } }
                            }
                            if (index == 0) {
                                Button(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
                                    Text(stringResource(label))
                                }
                            } else {
                                OutlinedButton(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
                                    Text(stringResource(label))
                                }
                            }
                        }
                        else -> {
                            if (status.release != null && phase in listOf(Phase.AVAILABLE, Phase.CANCELLED, Phase.WIFI_REQUIRED, Phase.FAILED, Phase.RETAINED_UNAVAILABLE)) {
                                Button(onClick = updater::download, modifier = Modifier.fillMaxWidth()) {
                                    Text(stringResource(R.string.ota_download))
                                }
                            }
                            OutlinedButton(onClick = updater::check, modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.ota_check))
                            }
                        }
                    }
                    if (otaCanRetryRetained(status)) {
                        OutlinedButton(onClick = updater::retryRetainedUpdate, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.ota_retry_retained))
                        }
                    }
                    if (otaCanReleaseSelection(status)) {
                        OutlinedButton(onClick = updater::releaseSelectionAndCheck, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.ota_check_keep_handoff))
                        }
                    }
                    if (!status.handedOff || phase == Phase.CLEANUP_FAILED) {
                        OutlinedButton(onClick = updater::discard, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.ota_discard))
                        }
                    }
                    TextButton(onClick = onClose, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.ota_close))
                    }
                }
            }
        }
    }
}
