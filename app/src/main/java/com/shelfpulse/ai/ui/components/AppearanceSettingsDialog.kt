package com.shelfpulse.ai.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.shelfpulse.ai.R
import com.shelfpulse.ai.ui.theme.ShelfPulseThemeMode

/** Explicitly scoped appearance controls; legacy scan surfaces stay dark. */
@Composable
internal fun AppearanceSettingsDialog(
    mode: ShelfPulseThemeMode,
    saving: Boolean,
    saveFailed: Boolean,
    onSelect: (ShelfPulseThemeMode) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text(stringResource(R.string.appearance_title)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()).selectableGroup(),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    stringResource(R.string.appearance_partial_scope),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                ShelfPulseThemeMode.entries.forEach { option ->
                    val label = when (option) {
                        ShelfPulseThemeMode.DARK -> R.string.appearance_dark
                        ShelfPulseThemeMode.LIGHT -> R.string.appearance_light
                        ShelfPulseThemeMode.SYSTEM -> R.string.appearance_system
                    }
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .selectable(selected = mode == option, enabled = !saving,
                                onClick = { if (mode != option) onSelect(option) }, role = Role.RadioButton),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(selected = mode == option, onClick = null, enabled = !saving)
                        Spacer(Modifier.width(12.dp))
                        Text(stringResource(label), color = MaterialTheme.colorScheme.onSurface)
                    }
                }
                if (saving) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (saveFailed) Text(stringResource(R.string.appearance_save_failed), color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss, enabled = !saving) { Text(stringResource(R.string.btn_close)) }
        }
    )
}
