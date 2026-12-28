package com.shelfpulse.ai.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.shelfpulse.ai.R
import com.shelfpulse.ai.domain.model.DetectionResult
import com.shelfpulse.ai.domain.model.ManualMarkerMode
import com.shelfpulse.ai.domain.model.ManualMarkerTap
import com.shelfpulse.ai.domain.model.parseManualMarkerCoordinate
import kotlin.math.roundToInt

/** Alternative input for known image coordinates; it does not identify products. */
@Composable
internal fun ManualMarkerControlsDialog(
    mode: ManualMarkerMode,
    detections: List<DetectionResult>,
    enabled: Boolean,
    onDismiss: () -> Unit,
    onAdd: (Float, Float) -> ManualMarkerTap,
    onReview: (String, Boolean) -> Boolean
) {
    var xInput by remember { mutableStateOf("") }
    var yInput by remember { mutableStateOf("") }
    var feedback by remember { mutableStateOf<Int?>(null) }
    val x = parseManualMarkerCoordinate(xInput)
    val y = parseManualMarkerCoordinate(yInput)
    val markers = detections.filter { it.isManualMarker }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.manual_marker_controls)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (mode == ManualMarkerMode.ADD) {
                    Column(
                        modifier = Modifier.heightIn(max = 300.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(stringResource(R.string.manual_marker_coordinate_help))
                        OutlinedTextField(
                            value = xInput,
                            onValueChange = { if (it.length <= 12) { xInput = it; feedback = null } },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            enabled = enabled,
                            label = { Text(stringResource(R.string.manual_marker_x)) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true,
                            isError = xInput.isNotEmpty() && x == null
                        )
                        OutlinedTextField(
                            value = yInput,
                            onValueChange = { if (it.length <= 12) { yInput = it; feedback = null } },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            enabled = enabled,
                            label = { Text(stringResource(R.string.manual_marker_y)) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true,
                            isError = yInput.isNotEmpty() && y == null
                        )
                        if ((xInput.isNotEmpty() && x == null) || (yInput.isNotEmpty() && y == null)) {
                            Text(stringResource(R.string.manual_marker_coordinate_invalid), color = MaterialTheme.colorScheme.error)
                        }
                    }
                } else {
                    if (markers.isEmpty()) Text(stringResource(R.string.manual_marker_review_empty))
                    else LazyColumn(
                        modifier = Modifier.heightIn(max = 300.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        itemsIndexed(markers) { index, marker ->
                            val coordinatesValid = marker.centerX.isFinite() && marker.centerY.isFinite() &&
                                marker.centerX in 0f..1f && marker.centerY in 0f..1f
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(stringResource(R.string.manual_marker_number, index + 1))
                                if (coordinatesValid) Text(stringResource(
                                    R.string.manual_marker_center,
                                    (marker.centerX * 10000f).roundToInt(),
                                    (marker.centerY * 10000f).roundToInt()
                                ))
                                Text(stringResource(if (marker.isExcluded)
                                    R.string.manual_marker_excluded else R.string.manual_marker_included))
                                OutlinedButton(
                                    onClick = {
                                        feedback = if (onReview(marker.id, marker.isExcluded)) {
                                            if (marker.isExcluded) R.string.manual_marker_restored
                                            else R.string.manual_marker_excluded
                                        } else R.string.manual_marker_action_stale
                                    },
                                    enabled = enabled && coordinatesValid,
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                ) {
                                    Text(stringResource(if (marker.isExcluded)
                                        R.string.manual_marker_restore_number else R.string.manual_marker_exclude_number, index + 1))
                                }
                            }
                        }
                    }
                }
                feedback?.let {
                    Text(stringResource(it), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                }
            }
        },
        confirmButton = {
            if (mode == ManualMarkerMode.ADD) Button(
                onClick = {
                    val validX = x ?: return@Button
                    val validY = y ?: return@Button
                    feedback = when (onAdd(validX, validY)) {
                        ManualMarkerTap.Add -> R.string.manual_marker_added
                        ManualMarkerTap.AlreadyMarked -> R.string.manual_marker_coordinate_duplicate
                        else -> R.string.manual_marker_action_stale
                    }
                },
                enabled = enabled && x != null && y != null,
                modifier = Modifier.heightIn(min = 48.dp)
            ) { Text(stringResource(R.string.manual_marker_add_point)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.manual_marker_close))
            }
        }
    )
}
