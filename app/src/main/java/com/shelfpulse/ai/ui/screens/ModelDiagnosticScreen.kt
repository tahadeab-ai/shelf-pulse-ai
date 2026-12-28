package com.shelfpulse.ai.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.shelfpulse.ai.R
import com.shelfpulse.ai.nativebridge.ModelStartupResult
import com.shelfpulse.ai.ui.theme.*

@Composable
fun ModelDiagnosticScreen(
    result: ModelStartupResult,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            shape = RoundedCornerShape(20.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Warning,
                    contentDescription = null,
                    tint = if (LocalShelfPulseShellDark.current) Amber500 else Color(ShelfPulseThemeFoundation.light.warning.foreground),
                    modifier = Modifier.size(56.dp)
                )

                Text(
                    text = stringResource(when (result) {
                        ModelStartupResult.ASSETS_UNAVAILABLE -> R.string.model_missing_title
                        ModelStartupResult.REPAIR_SLOTS_EXHAUSTED -> R.string.model_repair_slots_title
                        else -> R.string.model_init_failed_title
                    }),
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center
                )

                Text(
                    text = stringResource(when (result) {
                        ModelStartupResult.ASSETS_UNAVAILABLE -> R.string.model_missing_msg
                        ModelStartupResult.REPAIR_SLOTS_EXHAUSTED -> R.string.model_repair_slots_msg
                        else -> R.string.model_init_failed_msg
                    }),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )

                if (result.canRetry) {
                    Button(
                        onClick = onRetry,
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(text = stringResource(R.string.model_retry), color = MaterialTheme.colorScheme.onPrimary)
                    }
                }
            }
        }
    }
}
