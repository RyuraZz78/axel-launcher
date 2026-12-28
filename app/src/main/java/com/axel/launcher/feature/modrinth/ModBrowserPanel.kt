package com.axel.launcher.feature.modrinth

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.axel.launcher.feature.instance.Instance
import com.axel.launcher.feature.instance.InstanceRepository
import com.axel.launcher.feature.instance.LoaderType
import com.axel.launcher.feature.ui.IconLabel
import com.axel.launcher.feature.ui.MinimalIcon
import com.axel.launcher.feature.ui.MinimalIconKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

/** Satu baris status unduhan mod di panel Mod. */
private data class ModDownloadRow(
    val key: String,
    val title: String,
    val filename: String,
    val dependency: Boolean,
    val status: String,
    val progress: Float? = null,
    val error: Boolean = false,
)

private fun modrinthLoader(loader: LoaderType): String? = when (loader) {
    LoaderType.FABRIC -> "fabric"
    LoaderType.QUILT -> "quilt"
    LoaderType.FORGE -> "forge"
    LoaderType.NEOFORGE -> "neoforge"
    LoaderType.OPTIFINE -> null
    LoaderType.VANILLA -> null
}

private fun sanitizeModFilename(name: String): String =
    name.substringAfterLast('/').substringAfterLast('\\').trim()

private fun formatDownloads(n: Long): String = when {
    n >= 1_000_000 -> String.format(Locale.US, "%.1fM", n / 1_000_000.0)
    n >= 1_000 -> String.format(Locale.US, "%.1fk", n / 1_000.0)
    else -> n.toString()
}

/**
 * Panel tab Mod: cari mod di Modrinth, pilih instance tujuan, lalu unduh mod
 * beserta dependensi WAJIB yang kompatibel dengan versi MC + loader instance.
 * Seluruh panel (pemilih instance, pencarian, hasil, unduhan, mod terpasang)
 * berada dalam satu LazyColumn agar bisa di-scroll di layar landscape pendek.
 */
@Composable
fun ModBrowserPanel(
    modrinth: ModrinthClient,
    instances: List<Instance>,
    repo: InstanceRepository,
    onModsChanged: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    var selectedId by remember { mutableStateOf<String?>(null) }

    // Default: instance pertama yang mendukung mod; bila semua Vanilla pilih
    // yang pertama agar pesan "Vanilla tidak bisa mod" tetap terlihat jujur.
    LaunchedEffect(instances) {
        if (selectedId == null || instances.none { it.id == selectedId }) {
            selectedId = instances.firstOrNull {
                it.loader != LoaderType.VANILLA && it.loader != LoaderType.OPTIFINE
            }?.id ?: instances.firstOrNull()?.id
        }
    }
    val selected = instances.firstOrNull { it.id == selectedId }
    val loaderKey = selected?.let { modrinthLoader(it.loader) }

    var showInstanceMenu by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<ModSearchHit>>(emptyList()) }
    var totalHits by remember { mutableStateOf(0) }
    var searched by remember { mutableStateOf(false) }
    var searching by remember { mutableStateOf(false) }
    var searchError by remember { mutableStateOf<String?>(null) }

    var downloadJob by remember { mutableStateOf<Job?>(null) }
    var downloading by remember { mutableStateOf(false) }
    val downloadRowsFlow = remember { MutableStateFlow<List<ModDownloadRow>>(emptyList()) }
    val downloadRows by downloadRowsFlow.collectAsStateWithLifecycle()
    var resolvingProject by remember { mutableStateOf<String?>(null) }
    var installNote by remember { mutableStateOf<String?>(null) }
    var installError by remember { mutableStateOf<String?>(null) }

    var installedMods by remember { mutableStateOf<List<String>>(emptyList()) }
    var installedTick by remember { mutableStateOf(0) }
    LaunchedEffect(selectedId, installedTick) {
        val id = selectedId
        installedMods = if (id == null) emptyList()
        else runCatching { repo.listMods(id) }.getOrDefault(emptyList())
    }

    val busy = downloading

    fun updateRow(key: String, transform: (ModDownloadRow) -> ModDownloadRow) {
        downloadRowsFlow.update { list -> list.map { if (it.key == key) transform(it) else it } }
    }

    fun runSearch() {
        if (searching || busy) return
        val inst = selected ?: return
        val loader = loaderKey ?: return
        val q = query.trim()
        searching = true
        searchError = null
        results = emptyList()
        searched = false
        scope.launch {
            runCatching {
                val facets = "[[\"project_type:mod\"], [\"versions:${inst.minecraftVersion}\"]" +
                    ", [\"categories:$loader\"]]"
                modrinth.searchMods(q, limit = 20, offset = 0, facetsJson = facets)
            }.onSuccess {
                results = it.hits
                totalHits = it.total_hits
                searched = true
            }.onFailure { e ->
                if (e is CancellationException) throw e
                searchError = "Search failed: " + (e.message ?: "unknown")
                searched = true
            }
            searching = false
        }
    }

    fun downloadMod(hit: ModSearchHit) {
        val inst = selected ?: return
        val loader = loaderKey ?: return
        if (busy) return
        installNote = null
        installError = null
        installNote = "Preparing mod + dependencies for MC ${inst.minecraftVersion} + $loader…"
        resolvingProject = hit.project_id
        downloading = true
        val job = scope.launch {
          try {
            var plan: ModInstallPlan? = null
            try {
                plan = modrinth.resolveModInstall(
                    projectId = hit.project_id,
                    mcVersion = inst.minecraftVersion,
                    loader = loader,
                    projectTitle = hit.title,
                    projectIcon = hit.icon_url,
                )
            } catch (e: CancellationException) {
                resolvingProject = null
                installNote = null
                throw e
            } catch (e: Exception) {
                resolvingProject = null
                installNote = null
                installError = "Failed to prepare mod: " + (e.message ?: "unknown")
                return@launch
            }
            resolvingProject = null
            val safePlan = plan ?: return@launch
            val rows = safePlan.all.map { item ->
                ModDownloadRow(
                    key = item.projectId + ":" + item.versionId,
                    title = item.title,
                    filename = sanitizeModFilename(item.file.filename),
                    dependency = item.projectId != safePlan.main.projectId,
                    status = "Waiting",
                )
            }
            downloadRowsFlow.value = rows
            val modsDir = repo.modsDir(inst.id)
            var okCount = 0
            var failCount = 0
            installNote = "Downloading ${safePlan.all.size} files (1 mod + ${safePlan.dependencies.size} dependencies)…"
            for ((index, item) in safePlan.all.withIndex()) {
                val row = rows[index]
                val key = row.key
                val safeName = row.filename
                if (safeName.isBlank() || !safeName.endsWith(".jar", true) || safeName.contains("..")) {
                    updateRow(key) { it.copy(status = "Skipped: unsafe filename", error = true) }
                    failCount++
                    continue
                }
                val dest = File(modsDir, safeName)
                if (dest.exists() && dest.isFile && dest.length() > 0 &&
                    (item.file.size <= 0 || dest.length() == item.file.size)) {
                    updateRow(key) { it.copy(status = "Already exists (skipped)", progress = 1f) }
                    continue
                }
                updateRow(key) { it.copy(status = "Downloading…", progress = 0f) }
                try {
                    modrinth.downloadTo(item.file, dest) { p ->
                        val text = if (p < 0f) "Downloading…" else "Downloading " + (p * 100).toInt() + "%"
                        updateRow(key) { it.copy(status = text, progress = if (p < 0f) null else p) }
                    }
                    updateRow(key) { it.copy(status = "Done", progress = 1f) }
                    okCount++
                } catch (e: CancellationException) {
                    updateRow(key) { it.copy(status = "Cancelled", progress = null) }
                    for (j in index + 1 until rows.size) {
                        val k = rows[j].key
                        updateRow(k) { if (it.status == "Waiting") it.copy(status = "Cancelled") else it }
                    }
                    throw e
                } catch (e: Exception) {
                    updateRow(key) {
                        it.copy(status = "Failed: " + (e.message ?: "unknown"), progress = null, error = true)
                    }
                    failCount++
                }
            }
            runCatching { repo.refreshModCount(inst.id) }
            installedTick++
            onModsChanged()
            val notes = mutableListOf<String>()
            notes += "Done: $okCount files downloaded" + (if (failCount > 0) ", $failCount failed" else "")
            if (safePlan.skippedOptional.isNotEmpty()) {
                notes += "Optional dependencies not downloaded automatically: " +
                    safePlan.skippedOptional.joinToString(", ")
            }
            notes += safePlan.warnings
            installNote = notes.joinToString(" · ")
            installError = if (failCount > 0) {
                "Some files failed to download — check the status in the download list."
            } else null
          } finally {
            downloading = false
            resolvingProject = null
          }
        }
        downloadJob = job
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = PaddingValues(bottom = 12.dp),
    ) {
        // ── Pemilih instance tujuan ──
        item(key = "instance") {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.97f)),
            ) {
                Column(Modifier.padding(12.dp)) {
                    Text("Target instance for mod downloads", style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
                    Spacer(Modifier.height(6.dp))
                    if (instances.isEmpty()) {
                        Text("No instances yet. Create an instance in the Instance tab first (choose Fabric, Quilt, Forge, or NeoForge loader) before downloading mods.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
                    } else {
                        Box {
                            OutlinedButton(
                                onClick = { showInstanceMenu = true },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                val label = selected?.let {
                                    "${it.name} · MC ${it.minecraftVersion} · ${it.loaderLabel()} · ${it.modCount} mod"
                                } ?: "Select instance"
                                Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f))
                                MinimalIcon(MinimalIconKind.CHEVRON_DOWN, Modifier.size(16.dp), MaterialTheme.colorScheme.onSurface)
                            }
                            DropdownMenu(
                                expanded = showInstanceMenu,
                                onDismissRequest = { showInstanceMenu = false },
                            ) {
                                instances.forEach { inst ->
                                    val compatible = inst.loader != LoaderType.VANILLA && inst.loader != LoaderType.OPTIFINE
                                    DropdownMenuItem(
                                        text = {
                                            Column {
                                                Text(
                                                    inst.name,
                                                    fontWeight = if (inst.id == selectedId) FontWeight.Bold else FontWeight.Normal,
                                                )
                                                Text(
                                                    "MC ${inst.minecraftVersion} · ${inst.loaderLabel()} · ${inst.modCount} mod" +
                                                        when {
                                                            inst.loader == LoaderType.OPTIFINE -> " · OptiFine is not a mod loader"
                                                            !compatible -> " · Vanilla cannot load mods"
                                                            else -> ""
                                                        },
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            }
                                        },
                                        onClick = {
                                            showInstanceMenu = false
                                            if (inst.id != selectedId) {
                                                selectedId = inst.id
                                                results = emptyList()
                                                searched = false
                                                searchError = null
                                                installNote = null
                                                installError = null
                                            }
                                        },
                                        enabled = compatible || inst.id == selectedId,
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                        if (selected != null && loaderKey == null) {
                            val reason = if (selected.loader == LoaderType.OPTIFINE) {
                                "OptiFine is not a mod loader — Modrinth mods cannot be loaded in ${selected.name}. "
                            } else {
                                "${selected.name} uses the Vanilla loader — mods cannot be loaded. "
                            }
                            Text(reason + "Create or select a Fabric, Quilt, Forge, or NeoForge instance.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error)
                        } else if (selected != null) {
                            Text("Mods are downloaded to the game/mods folder of ${selected.name} with required dependencies matching Minecraft ${selected.minecraftVersion} + $loaderKey.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }

        // ── Pencarian ──
        item(key = "search") {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.97f)),
            ) {
                Column(Modifier.padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = query,
                            onValueChange = { query = it },
                            singleLine = true,
                            enabled = !searching && !busy,
                            label = { Text("Search mods on Modrinth") },
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(6.dp))
                        Button(
                            onClick = { runSearch() },
                            enabled = query.isNotBlank() && !searching && !busy && selected != null && loaderKey != null,
                        ) { if (searching) Text("Searching…") else IconLabel(MinimalIconKind.SEARCH, "Search", tint = MaterialTheme.colorScheme.onPrimary) }
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Source: Modrinth (unofficial) · internet required · results are filtered by the instance's MC version + loader. Required dependencies are downloaded automatically; optional ones are not.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    searchError?.let {
                        Spacer(Modifier.height(4.dp))
                        Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                    if (searched && !searching && searchError == null) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            when {
                                totalHits == 0 -> "No matching mods."
                                results.size < totalHits -> "$totalHits results found (showing top ${results.size})."
                                else -> "$totalHits results found."
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    installError?.let {
                        Spacer(Modifier.height(4.dp))
                        Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                    installNote?.let {
                        Spacer(Modifier.height(4.dp))
                        Text(it, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface)
                    }
                }
            }
        }

        // ── Daftar unduhan (mod + dependensi) ──
        if (downloadRows.isNotEmpty()) {
            item(key = "dl-header") {
                Row(Modifier.fillMaxWidth().padding(top = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Mod downloads", style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f))
                    if (busy) {
                        OutlinedButton(onClick = { downloadJob?.cancel() }) { Text("Cancel") }
                    }
                }
            }
            // Key stabil per baris: perubahan status/progress tidak membuat item baru.
            items(downloadRows, key = { "dl-" + it.key }) { row ->
                ModDownloadCard(row)
            }
        }

        // ── Hasil pencarian ──
        if (results.isNotEmpty()) {
            item(key = "results-header") {
                Text("Search results", style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(top = 2.dp))
            }
            items(results, key = { "hit-" + it.project_id }) { hit ->
                ModResultCard(
                    hit = hit,
                    enabled = !busy && selected != null && loaderKey != null && !searching,
                    preparing = resolvingProject == hit.project_id,
                    onDownload = { downloadMod(hit) },
                )
            }
        }

        // ── Mod terpasang di instance terpilih ──
        if (selected != null) {
            item(key = "installed-header") {
                Text("Installed mods in ${selected.name} (${installedMods.size})",
                    style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.padding(top = 2.dp))
            }
            if (installedMods.isEmpty()) {
                item(key = "installed-empty") {
                    Text("No .jar files in this instance's game/mods folder yet.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else {
                items(installedMods, key = { "inst-" + it }) { name ->
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.95f)),
                    ) {
                        Text(name, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

@Composable
private fun ModDownloadCard(row: ModDownloadRow) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.95f)),
    ) {
        Column(Modifier.padding(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(row.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f),
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (row.dependency) {
                    Text("dependency", style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                }
            }
            Text(row.filename, style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(3.dp))
            val p = row.progress
            if (p != null && p < 1f && !row.error) {
                LinearProgressIndicator(
                    progress = { p.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(3.dp))
            }
            Text(row.status, style = MaterialTheme.typography.labelSmall,
                color = if (row.error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
        }
    }
}

@Composable
private fun ModResultCard(
    hit: ModSearchHit,
    enabled: Boolean,
    preparing: Boolean,
    onDownload: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.97f)),
    ) {
        Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(44.dp).clip(RoundedCornerShape(10.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center,
            ) {
                val icon = hit.icon_url
                if (!icon.isNullOrBlank()) {
                    AsyncImage(
                        model = icon,
                        contentDescription = "Icon " + hit.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Text(hit.title.take(1).uppercase(), fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(hit.title, style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (hit.description.isNotBlank()) {
                    Text(hit.description, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                Text(formatDownloads(hit.downloads) + " downloads · Modrinth",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.width(8.dp))
            Button(onClick = onDownload, enabled = enabled && !preparing) {
                if (preparing) Text("Preparing…") else IconLabel(MinimalIconKind.DOWNLOAD, "Download", tint = MaterialTheme.colorScheme.onPrimary)
            }
        }
    }
}
