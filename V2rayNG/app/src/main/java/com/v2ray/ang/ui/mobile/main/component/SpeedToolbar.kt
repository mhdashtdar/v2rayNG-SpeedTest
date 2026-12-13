package com.v2ray.ang.ui.mobile.main.component

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.v2ray.ang.R
import com.v2ray.ang.ui.mobile.main.*

@Composable
internal fun SpeedToolbar(state: MainUiState, action: (MainAction) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            SpeedTile("Real Delay", R.drawable.ic_stopwatch_24dp, !state.isTesting, Modifier.weight(1f)) { action(MainAction.TestRealAllServers) }
            SpeedTile("Download", R.drawable.ic_cloud_download_24dp, !state.isTesting && !state.isRunning, Modifier.weight(1f)) { action(MainAction.TestDownloadAll) }
            SpeedTile("Auto Connect", R.drawable.ic_flash_on_24dp, !state.isTesting && !state.isRunning, Modifier.weight(1f), MaterialTheme.colorScheme.primaryContainer) { action(MainAction.AutoDownloadConnect) }
            SpeedTile("Stop", R.drawable.ic_stop_24dp, state.isTesting, Modifier.weight(1f), MaterialTheme.colorScheme.errorContainer) { action(MainAction.StopTests) }
        }
        if (state.isTesting) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text(if (state.autoMode) "Auto Connect" else "Testing", style = MaterialTheme.typography.titleSmall)
                    if (state.autoMode) Text("TCP  →  Real Delay  →  Download  →  Connect", style = MaterialTheme.typography.bodySmall)
                    Text(state.probeStage.ifBlank { "Testing…" }, style = MaterialTheme.typography.bodySmall)
                    val total = state.speedNames.size
                    if (state.speedSort && total > 0) {
                        val done = state.speedResults.size.coerceAtMost(total)
                        LinearProgressIndicator(progress = { done.toFloat() / total }, modifier = Modifier.fillMaxWidth())
                        Text("$done / $total")
                    } else LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            FilledTonalButton(onClick = { action(MainAction.SortByTestResults) }, enabled = !state.isTesting) { Text(if (state.speedSort) "↕ Sort speed" else "↕ Sort delay") }
        }
    }
}

@Composable
private fun SpeedTile(label: String, icon: Int, enabled: Boolean, modifier: Modifier, color: Color = MaterialTheme.colorScheme.surfaceVariant, click: () -> Unit) {
    Card(onClick = click, enabled = enabled, modifier = modifier.height(88.dp), shape = RoundedCornerShape(12.dp), colors = CardDefaults.cardColors(containerColor = color)) {
        Column(Modifier.fillMaxSize().padding(4.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Icon(painterResource(icon), null, Modifier.size(26.dp))
            Text(label, textAlign = TextAlign.Center, style = MaterialTheme.typography.labelMedium)
        }
    }
}
