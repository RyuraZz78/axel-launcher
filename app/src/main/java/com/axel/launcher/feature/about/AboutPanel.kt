package com.axel.launcher.feature.about

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * Tab About (menggantikan Dashboard): informasi aplikasi, versi, kredit
 * artefak resmi yang dipakai, dan statistik ringan perangkat/instance.
 */
@Composable
fun AboutPanel(
    versionName: String,
    instanceCount: Int,
    totalPlaytimeSeconds: Long,
    deviceMemoryTotalMb: Long,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            border = BorderStroke(2.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.97f)
            ),
        ) {
            Column(Modifier.padding(16.dp)) {
                Text("Axel Launcher", style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Black, color = MaterialTheme.colorScheme.onSurface)
                Text("Version " + versionName, style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.height(8.dp))
                AboutLine("Instances", instanceCount.toString() + " installed")
                AboutLine("Total playtime", (totalPlaytimeSeconds / 3600).toString() + " h")
                AboutLine("Device RAM", deviceMemoryTotalMb.toString() + " MB")
                Spacer(Modifier.height(10.dp))
                Text("Credits & official sources", style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
                Spacer(Modifier.height(4.dp))
                val credits = listOf(
                    "Mojang",
                    "Fabric / Quilt / Forge / NeoForge",
                    "Modrinth API v2",
                    "PojavLauncherTeam",
                    "Media3 ExoPlayer",
                    "github.com/RyuraZz78/axel-launcher",
                )
                Text(
                    credits.joinToString("\n") { "• " + it },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun AboutLine(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Text(label, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(120.dp))
        Text(value, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.SemiBold)
    }
}
