package com.shelfpulse.ai.ui.components

import android.icu.text.TimeZoneNames
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.shelfpulse.ai.R
import com.shelfpulse.ai.domain.model.ReportTimeZone
import java.util.Date
import java.util.Locale
import java.util.TimeZone

private data class ZoneRow(val id: String, val city: String, val name: String, val offset: String)

@Composable
internal fun ReportTimeZoneDialog(
    selected: String?,
    deviceZone: TimeZone,
    saving: Boolean,
    failed: Boolean,
    onSelect: (String?) -> Unit,
    onDismiss: () -> Unit
) {
    var query by rememberSaveable { mutableStateOf("") }
    val locale = LocalConfiguration.current.locales[0] ?: Locale.getDefault()
    val now = remember { System.currentTimeMillis() }
    val entries = remember(locale, now) {
        val names = TimeZoneNames.getInstance(locale)
        ReportTimeZone.availableIds.map { id ->
            val zone = ReportTimeZone.resolve(id)
            val location = names.getExemplarLocationName(id)?.takeIf { it.isNotBlank() }
                ?: id.replace('_', ' ').replace("/", " / ")
            ZoneRow(id, location,
                zone.getDisplayName(zone.inDaylightTime(Date(now)), TimeZone.LONG, locale),
                ReportTimeZone.offsetLabel(zone, now))
        }
    }
    val normalized = query.trim().replace('_', ' ')
    val matches = remember(entries, normalized) {
        entries.filter { row ->
            listOf(row.id.replace('_', ' '), row.city, row.name, row.offset).any {
                it.contains(normalized, ignoreCase = true)
            }
        }
    }
    val deviceLabel = stringResource(R.string.report_timezone_device)
    val showDevice = normalized.isEmpty() || deviceLabel.contains(normalized, ignoreCase = true) ||
        deviceZone.id.contains(normalized, ignoreCase = true) ||
        ReportTimeZone.offsetLabel(deviceZone, now).contains(normalized, ignoreCase = true)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.report_timezone_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.report_timezone_description),
                    style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(value = query, onValueChange = { query = it },
                    enabled = !saving, modifier = Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text(stringResource(R.string.report_timezone_search)) })
                if (saving) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (failed) Text(stringResource(R.string.report_timezone_save_failed),
                    color = MaterialTheme.colorScheme.error)
                // Reserve space for the status and search before measuring the scrolling results.
                LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 280.dp).selectableGroup()) {
                    if (showDevice) {
                        item(key = "device") {
                            ZoneOption(deviceLabel, "${deviceZone.id} • ${ReportTimeZone.offsetLabel(deviceZone, now)}",
                                selected == null, !saving) { onSelect(null) }
                        }
                    }
                    items(matches, key = { it.id }) { row ->
                        ZoneOption(row.city, "${row.id} • ${row.offset}\n${row.name}",
                            selected == row.id, !saving) { onSelect(row.id) }
                    }
                    if (matches.isEmpty() && !showDevice) {
                        item { Text(stringResource(R.string.report_timezone_no_results),
                            modifier = Modifier.padding(vertical = 8.dp)) }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss, enabled = !saving) { Text(stringResource(android.R.string.cancel)) }
        }
    )
}

@Composable
private fun ZoneOption(title: String, detail: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected, enabled = enabled,
        role = Role.RadioButton, onClick = onClick).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(detail, style = MaterialTheme.typography.bodySmall)
        }
    }
}
