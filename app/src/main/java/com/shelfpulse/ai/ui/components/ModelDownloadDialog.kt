package com.shelfpulse.ai.ui.components

import androidx.annotation.StringRes
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.shelfpulse.ai.R
import com.shelfpulse.ai.modeldownload.ModelCatalogContract
import com.shelfpulse.ai.nativebridge.ModelBuildProfile
import com.shelfpulse.ai.ui.NavigationTab

internal fun modelDownloadEntryVisible(profile: ModelBuildProfile, tab: NavigationTab): Boolean =
    profile == ModelBuildProfile.DOWNLOADABLE_ENGINE_DORMANT &&
        (tab == NavigationTab.HISTORY || tab == NavigationTab.LIVE_SCAN || tab == NavigationTab.VIDEO_AUDIT)

@StringRes
internal fun modelDownloadStatus(trustConfigured: Boolean): Int =
    if (trustConfigured) R.string.model_download_not_enabled else R.string.model_download_no_trust

/**
 * Read-only model-management entry for the dormant downloadable profile.
 * Trust configuration is an in-memory predicate, not a catalog request.
 * Even if a future build configures a key, this modal cannot download or
 * activate: the explicit controller/transport UI and engine acceptance
 * gates must be qualified first. No operation or review is saved/restored.
 */
@Composable
internal fun ModelDownloadDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.model_download_title)) },
        text = {
            Text(
                text = stringResource(modelDownloadStatus(ModelCatalogContract.trustConfigured())),
                modifier = Modifier.verticalScroll(rememberScrollState())
            )
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.btn_close)) }
        }
    )
}
