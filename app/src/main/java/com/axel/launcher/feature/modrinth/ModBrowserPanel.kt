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
    LoaderType.VANILLA -> null
}

private fun sanitizeModFilename(name: String): String =
    name.substringAfterLast('/').substringAfterLast('\\').trim()

private fun formatDownloads(n: Long): String = when {
    n >= 1_000_000 -> String.format(Locale.US, "%.1f jt", n / 1_000_000.0)
    n >= 1_000 -> String.format(Locale.US, "%.1f rb", n / 1_000.0)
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
            selectedId = instances.firstOrNull { it.loader != LoaderType.VANILLA }?.id
                ?: instances.firstOrNull()?.id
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
                searchError = "Pencarian gagal: " + (e.message ?: "tidak diketahui")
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
        installNote = "Menyiapkan mod + dependensi untuk MC ${inst.minecraftVersion} + $loader…"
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
                installError = "Gagal menyiapkan mod: " + (e.message ?: "tidak diketahui")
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
                    status = "Menunggu",
                )
            }
            downloadRowsFlow.value = rows
            val modsDir = repo.modsDir(inst.id)
            var okCount = 0
            var failCount = 0
            installNote = "Mengunduh ${safePlan.all.size} file (1 mod + ${safePlan.dependencies.size} dependensi)…"
            for ((index, item) in safePlan.all.withIndex()) {
                val row = rows[index]
                val key = row.key
                val safeName = row.filename
                if (safeName.isBlank() || !safeName.endsWith(".jar", true) || safeName.contains("..")) {
                    updateRow(key) { it.copy(status = "Dilewati: nama file tidak aman", error = true) }
                    failCount++
                    continue
                }
                val dest = File(modsDir, safeName)
                if (dest.exists() && dest.isFile && dest.length() > 0 &&
                    (item.file.size <= 0 || dest.length() == item.file.size)) {
                    updateRow(key) { it.copy(status = "Sudah ada (dilewati)", progress = 1f) }
                    continue
                }
                updateRow(key) { it.copy(status = "Mengunduh…", progress = 0f) }
                try {
                    modrinth.downloadTo(item.file, dest) { p ->
                        val text = if (p < 0f) "Mengunduh…" else "Mengunduh " + (p * 100).toInt() + "%"
                        updateRow(key) { it.copy(status = text, progress = if (p < 0f) null else p) }
                    }
                    updateRow(key) { it.copy(status = "Selesai", progress = 1f) }
                    okCount++
                } catch (e: CancellationException) {
                    updateRow(key) { it.copy(status = "Dibatalkan", progress = null) }
                    for (j in index + 1 until rows.size) {
                        val k = rows[j].key
                        updateRow(k) { if (it.status == "Menunggu") it.copy(status = "Dibatalkan") else it }
                    }
                    throw e
                } catch (e: Exception) {
                    updateRow(key) {
                        it.copy(status = "Gagal: " + (e.message ?: "tidak diketahui"), progress = null, error = true)
                    }
                    failCount++
                }
            }
            runCatching { repo.refreshModCount(inst.id) }
            installedTick++
            onModsChanged()
            val notes = mutableListOf<String>()
            notes += "Selesai: $okCount file diunduh" + (if (failCount > 0) ", $failCount gagal" else "")
            if (safePlan.skippedOptional.isNotEmpty()) {
                notes += "Dependensi opsional tidak diunduh otomatis: " +
                    safePlan.skippedOptional.joinToString(", ")
            }
            notes += safePlan.warnings
            installNote = notes.joinToString(" · ")
            installError = if (failCount > 0) {
                "Sebagian file gagal diunduh — lihat status di daftar unduhan."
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
                    Text("Instance tujuan unduhan mod", style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
                    Spacer(Modifier.height(6.dp))
                    if (instances.isEmpty()) {
                        Text("Belum ada instance. Buat instance dulu di tab Instance (pilih loader Fabric, Quilt, Forge, atau NeoForge) sebelum mengunduh mod.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
                    } else {
                        Box {
                            OutlinedButton(
                                onClick = { showInstanceMenu = true },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                val label = selected?.let {
                                    "${it.name} · MC ${it.minecraftVersion} · ${it.loaderLabel()} · ${it.modCount} mod"
                                } ?: "Pilih instance"
                                Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f))
                                Text(" ▾")
                            }
                            DropdownMenu(
                                expanded = showInstanceMenu,
                                onDismissRequest = { showInstanceMenu = false },
                            ) {
                                instances.forEach { inst ->
                                    val compatible = inst.loader != LoaderType.VANILLA
                                    DropdownMenuItem(
                                        text = {
                                            Column {
                                                Text(
                                                    inst.name,
                                                    fontWeight = if (inst.id == selectedId) FontWeight.Bold else FontWeight.Normal,
                                                )
                                                Text(
                                                    "MC ${inst.minecraftVersion} · ${inst.loaderLabel()} · ${inst.modCount} mod" +
                                                        if (!compatible) " · Vanilla tidak bisa mod" else "",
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
                            Text("Instance ${selected.name} memakai loader Vanilla — mod tidak bisa dimuat. " +
                                "Buat atau pilih instance Fabric, Quilt, Forge, atau NeoForge.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error)
                        } else if (selected != null) {
                            Text("Mod diunduh ke folder game/mods instance ${selected.name} beserta dependensi wajib yang cocok untuk Minecraft ${selected.minecraftVersion} + $loaderKey.",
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
                            label = { Text("Cari mod di Modrinth") },
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(6.dp))
                        Button(
                            onClick = { runSearch() },
                            enabled = query.isNotBlank() && !searching && !busy && selected != null && loaderKey != null,
                        ) { Text(if (searching) "Mencari…" else "Cari") }
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Sumber: Modrinth (tidak resmi) · butuh internet · hasil difilter sesuai versi MC + loader instance. Dependensi wajib diunduh otomatis, dependensi opsional tidak.",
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
                                totalHits == 0 -> "Tidak ada mod yang cocok."
                                results.size < totalHits -> "$totalHits hasil ditemukan (menampilkan ${results.size} teratas)."
                                else -> "$totalHits hasil ditemukan."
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
                    Text("Unduhan mod", style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f))
                    if (busy) {
                        OutlinedButton(onClick = { downloadJob?.cancel() }) { Text("Batalkan") }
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
                Text("Hasil pencarian", style = MaterialTheme.typography.titleSmall,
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
                Text("Mod terpasang di ${selected.name} (${installedMods.size})",
                    style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.padding(top = 2.dp))
            }
            if (installedMods.isEmpty()) {
                item(key = "installed-empty") {
                    Text("Belum ada file .jar di folder game/mods instance ini.",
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
                    Text("dependensi", style = MaterialTheme.typography.labelSmall,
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
                        contentDescription = "Ikon " + hit.title,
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
                Text(formatDownloads(hit.downloads) + " unduhan · Modrinth",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.width(8.dp))
            Button(onClick = onDownload, enabled = enabled && !preparing) {
                Text(if (preparing) "Menyiapkan…" else "Unduh")
            }
        }
    }
}
