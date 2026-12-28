package com.axel.launcher.feature.modrinth

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import coil.compose.AsyncImage
import com.axel.launcher.core.memory.MemoryGuard
import com.axel.launcher.feature.instance.Instance
import com.axel.launcher.feature.instance.InstanceDownloader
import com.axel.launcher.feature.instance.InstanceRepository
import com.axel.launcher.feature.instance.InstanceStatus
import com.axel.launcher.feature.instance.InstallRequest
import com.axel.launcher.feature.instance.LoaderType
import com.axel.launcher.feature.instance.MinecraftDownloadService
import com.axel.launcher.feature.launch.ModLoaderClient
import com.axel.launcher.feature.launch.ModLoaderException
import com.axel.launcher.feature.minecraft.MojangClient
import com.axel.launcher.feature.minecraft.MojangVersionEntry
import com.axel.launcher.feature.ui.IconLabel
import com.axel.launcher.feature.ui.MinimalIcon
import com.axel.launcher.feature.ui.MinimalIconKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

// Loader yang dikenal di Modrinth (kunci facet/version.loaders).
private val MODPACK_LOADERS = listOf("fabric", "quilt", "forge", "neoforge")

private fun loaderTypeFor(key: String): LoaderType? = when (key.lowercase()) {
    "fabric" -> LoaderType.FABRIC
    "quilt" -> LoaderType.QUILT
    "forge" -> LoaderType.FORGE
    "neoforge" -> LoaderType.NEOFORGE
    else -> null
}

private fun loaderLabelOf(loader: LoaderType): String = when (loader) {
    LoaderType.VANILLA -> "Vanilla"
    LoaderType.FABRIC -> "Fabric"
    LoaderType.QUILT -> "Quilt"
    LoaderType.FORGE -> "Forge"
    LoaderType.NEOFORGE -> "NeoForge"
    LoaderType.OPTIFINE -> "OptiFine"
}

/** Perkiraan urutan versi Minecraft/loader (angka lebih besar = lebih baru). */
private fun versionRank(v: String): Long {
    val core = v.substringBefore('-').substringBefore(' ')
    var acc = 0L
    var weight = 1_000_000L
    for (part in core.split('.', '_', '+')) {
        val n = part.takeWhile { it.isDigit() }.toLongOrNull() ?: 0L
        acc += n * weight
        weight = (weight / 1000L).coerceAtLeast(1L)
    }
    return acc
}

private fun sortVersionsDesc(list: List<String>): List<String> =
    list.distinct().sortedWith(compareByDescending<String> { versionRank(it) }.thenByDescending { it })

private fun fmtDownloads(n: Long): String = when {
    n >= 1_000_000 -> String.format(Locale.US, "%.1fM", n / 1_000_000.0)
    n >= 1_000 -> String.format(Locale.US, "%.1fk", n / 1_000.0)
    else -> n.toString()
}

private fun fmtSizeMb(bytes: Long): String =
    if (bytes <= 0) "" else String.format(Locale.US, "%.1f MB", bytes / 1_048_576.0)

/**
 * Dialog pemasang Modpack Modrinth — dipisah dari wizard New Instance.
 * Alur:
 *  1) Cari/pilih modpack (filter loader + versi Minecraft, urut unduhan
 *     populer, tombol Load more).
 *  2) Pilih VERSI modpack (bisa difilter versi MC + loader), lalu pilih
 *     versi Minecraft & MOD LOADER (Fabric/Quilt/Forge/NeoForge) yang
 *     didukung versi tersebut, lalu versi loader yang cocok (terbaru default).
 *  3) CONFIRM: buat instance, unduh Minecraft resmi + loader + .mrpack di
 *     foreground service, lalu pasang isi .mrpack (mods + overrides) ke
 *     folder game instance.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ModpackDialog(
    mojang: MojangClient,
    loaderClient: ModLoaderClient,
    modrinth: ModrinthClient,
    repo: InstanceRepository,
    onDone: (Instance) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var step by remember { mutableIntStateOf(0) } // 0 = browse, 1 = configure, 2 = download, 3 = import configure

    // Daftar versi Minecraft resmi (Mojang manifest) — untuk filter + InstallRequest.
    var mcEntries by remember { mutableStateOf<List<MojangVersionEntry>>(emptyList()) }
    var manifestError by remember { mutableStateOf<String?>(null) }
    var loadingManifest by remember { mutableStateOf(false) }
    fun loadManifest() {
        if (loadingManifest) return
        loadingManifest = true; manifestError = null
        scope.launch {
            runCatching { mojang.fetchManifest().versions }
                .onSuccess { list -> mcEntries = list; loadingManifest = false }
                .onFailure { e ->
                    loadingManifest = false
                    manifestError = "Failed to load Mojang manifest: " + (e.message ?: "unknown")
                }
        }
    }

    // ── Langkah 1: browse / cari modpack ──
    var query by remember { mutableStateOf("") }
    var browseLoader by remember { mutableStateOf<String?>(null) }
    var browseMc by remember { mutableStateOf<String?>(null) }
    var results by remember { mutableStateOf<List<ModSearchHit>>(emptyList()) }
    var totalHits by remember { mutableIntStateOf(0) }
    var searching by remember { mutableStateOf(false) }
    var searched by remember { mutableStateOf(false) }
    var loadingMore by remember { mutableStateOf(false) }
    var searchError by remember { mutableStateOf<String?>(null) }
    var showMcMenu by remember { mutableStateOf(false) }

    fun runSearch() {
        if (searching) return
        searching = true; searchError = null; searched = false; loadingMore = false
        scope.launch {
            runCatching { modrinth.searchModpacks(query, 20, 0, browseMc, browseLoader) }
                .onSuccess { r ->
                    results = r.hits; totalHits = r.total_hits
                    searched = true; searching = false
                }
                .onFailure { e ->
                    searching = false; searched = true
                    searchError = "Failed to search modpacks: " + (e.message ?: "unknown")
                }
        }
    }
    fun loadMore() {
        if (searching || loadingMore || results.size >= totalHits) return
        loadingMore = true; searchError = null
        val offset = results.size
        scope.launch {
            runCatching { modrinth.searchModpacks(query, 20, offset, browseMc, browseLoader) }
                .onSuccess { r ->
                    results = results + r.hits.filter { h -> results.none { it.project_id == h.project_id } }
                    totalHits = r.total_hits
                    loadingMore = false
                }
                .onFailure { e ->
                    loadingMore = false
                    searchError = "Failed to load more: " + (e.message ?: "unknown")
                }
        }
    }

    // ── Langkah 2: konfigurasi versi + modloader ──
    var selectedHit by remember { mutableStateOf<ModSearchHit?>(null) }
    var versions by remember { mutableStateOf<List<ModVersion>>(emptyList()) }
    var loadingVersions by remember { mutableStateOf(false) }
    var versionsError by remember { mutableStateOf<String?>(null) }
    var packMcFilter by remember { mutableStateOf<String?>(null) }
    var packLoaderFilter by remember { mutableStateOf<String?>(null) }
    var selectedVersion by remember { mutableStateOf<ModVersion?>(null) }
    var chosenMc by remember { mutableStateOf<String?>(null) }
    var chosenLoader by remember { mutableStateOf<LoaderType?>(null) }
    var loaderVersions by remember { mutableStateOf<List<String>>(emptyList()) }
    var loadingLoader by remember { mutableStateOf(false) }
    var loaderError by remember { mutableStateOf<String?>(null) }
    var chosenLoaderVer by remember { mutableStateOf<String?>(null) }
    var name by remember { mutableStateOf("") }
    var nameEdited by remember { mutableStateOf(false) }
    var installError by remember { mutableStateOf<String?>(null) }
    var localPhase by remember { mutableStateOf("") }
    var created by remember { mutableStateOf<Instance?>(null) }
    var installRequest by remember { mutableStateOf<InstallRequest?>(null) }
    val downloadState by InstanceDownloader.state.collectAsState()
    val live = downloadState?.takeIf { installRequest != null && it.request == installRequest }

    // Izin notifikasi Android 13+ (opsional: unduhan tetap jalan walau ditolak).
    val notifPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

    // ── Impor file modpack lokal: state + helper ──
    var importInfo by remember { mutableStateOf<LocalPackInfo?>(null) }
    var importFile by remember { mutableStateOf<File?>(null) }
    var importing by remember { mutableStateOf(false) }
    var importError by remember { mutableStateOf<String?>(null) }

    fun clearImport() {
        importFile?.let { f -> runCatching { if (f.exists()) f.delete() } }
        importFile = null
        importInfo = null
        importError = null
        importing = false
    }

    fun closeDialog() {
        if (step != 2 || !InstanceDownloader.isRunning) clearImport()
        onDismiss()
    }

    fun beginImport(uri: Uri) {
        if (importing) return
        importing = true
        importError = null
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    val dir = File(context.cacheDir, "modpack-import").apply { mkdirs() }
                    // Bersihkan sisa impor lama yang sudah tidak dipakai (> 6 jam).
                    val now = System.currentTimeMillis()
                    dir.listFiles()?.forEach { old ->
                        if (old.isFile && now - old.lastModified() > 6L * 3600L * 1000L) {
                            runCatching { old.delete() }
                        }
                    }
                    val display = runCatching {
                        context.contentResolver.query(
                            uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null
                        )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
                    }.getOrNull()
                    val safeName = (display ?: uri.lastPathSegment ?: "modpack.zip")
                        .substringAfterLast('/').substringAfterLast('\\')
                        .replace(Regex("[^A-Za-z0-9._-]"), "_").take(64).ifBlank { "modpack.zip" }
                    val tmp = File(dir, now.toString() + "-" + safeName)
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        tmp.outputStream().use { out -> input.copyTo(out, 64 * 1024) }
                    } ?: error("Could not open the selected file.")
                    val info = inspectLocalPack(tmp, safeName.substringBeforeLast('.'))
                    tmp to info
                }
            }.onSuccess { pair ->
                val tmp = pair.first
                val info = pair.second
                importFile?.let { old -> runCatching { if (old.exists() && old != tmp) old.delete() } }
                importFile = tmp
                importInfo = info
                importing = false
                selectedHit = null
                selectedVersion = null
                created = null
                installRequest = null
                chosenMc = info.mcVersion
                chosenLoader = loaderTypeFor(info.loaderKey.orEmpty())
                chosenLoaderVer = info.loaderVersion
                loaderVersions = emptyList(); loaderError = null; loadingLoader = false
                nameEdited = false
                name = info.name
                installError = null
                step = 3
                if (mcEntries.isEmpty() && !loadingManifest) loadManifest()
                if (chosenMc.isNullOrBlank()) {
                    chosenMc = mcEntries.firstOrNull { it.type == "release" }?.id
                }
            }.onFailure { e ->
                importing = false
                importError = "Failed to import file: " + (e.message ?: "unknown error")
            }
        }
    }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) beginImport(uri)
    }

    fun openConfigure(hit: ModSearchHit) {
        clearImport()
        created = null
        installRequest = null
        selectedHit = hit
        step = 1
        versions = emptyList(); loadingVersions = true; versionsError = null
        packMcFilter = null; packLoaderFilter = null
        selectedVersion = null; chosenMc = null; chosenLoader = null
        loaderVersions = emptyList(); chosenLoaderVer = null; loaderError = null; loadingLoader = false
        installError = null
        if (mcEntries.isEmpty() && !loadingManifest) loadManifest()
        scope.launch {
            runCatching { modrinth.projectVersions(hit.project_id) }
                .onSuccess { list ->
                    // Terbaru dulu berdasarkan tanggal terbit (fallback: urutan API).
                    versions = list.sortedByDescending { it.date_published }
                    loadingVersions = false
                }
                .onFailure { e ->
                    loadingVersions = false
                    versionsError = "Failed to load modpack versions: " + (e.message ?: "unknown")
                }
        }
    }

    fun selectVersion(v: ModVersion) {
        selectedVersion = v
        val mcs = sortVersionsDesc(v.game_versions)
        chosenMc = mcs.firstOrNull()
        val loaders = v.loaders.mapNotNull { loaderTypeFor(it) }.distinct()
        chosenLoader = loaders.firstOrNull { it == LoaderType.FABRIC }
            ?: loaders.firstOrNull { it == LoaderType.QUILT }
            ?: loaders.firstOrNull { it == LoaderType.NEOFORGE }
            ?: loaders.firstOrNull { it == LoaderType.FORGE }
            ?: loaders.firstOrNull()
        loaderVersions = emptyList(); chosenLoaderVer = null; loaderError = null; loadingLoader = false
        installError = null
        if (!nameEdited) {
            val verLabel = v.version_number.ifBlank { v.name }
            name = ((selectedHit?.title ?: "") + " " + verLabel).trim()
        }
    }

    // Versi loader yang cocok dengan pasangan MC + loader terpilih.
    LaunchedEffect(chosenMc, chosenLoader, selectedVersion?.id, importInfo?.loaderVersion, importInfo?.format) {
        val mc = chosenMc
        val loader = chosenLoader
        if (mc.isNullOrBlank() || loader == null || loader == LoaderType.VANILLA) {
            loaderVersions = emptyList(); chosenLoaderVer = null
            loaderError = null; loadingLoader = false
            return@LaunchedEffect
        }
        val pinned = importInfo?.loaderVersion?.takeIf { it.isNotBlank() }
        loadingLoader = true; loaderError = null; loaderVersions = emptyList()
        chosenLoaderVer = pinned
        runCatching {
            when (loader) {
                LoaderType.FABRIC -> loaderClient.fabricLoaderVersions()
                LoaderType.QUILT -> loaderClient.quiltLoaderVersions()
                LoaderType.FORGE -> loaderClient.forgeVersionsFor(mc)
                LoaderType.NEOFORGE -> loaderClient.neoForgeVersionsFor(mc)
                LoaderType.OPTIFINE -> emptyList()
                LoaderType.VANILLA -> emptyList()
            }
        }.onSuccess { list ->
            // Pertahankan urutan resmi (terbaru dulu dari metadata). Versi loader
            // yang terdeteksi dari file impor tetap tersedia dan diprioritaskan.
            val merged = if (pinned != null) listOf(pinned) + list.filter { it != pinned } else list
            loaderVersions = merged
            chosenLoaderVer = pinned ?: list.firstOrNull()
            loadingLoader = false
        }.onFailure { e ->
            loadingLoader = false
            loaderError = (e as? ModLoaderException)?.message
                ?: ("Failed to load " + loader.name + " versions: " + (e.message ?: "unknown"))
            if (pinned != null) {
                // Metadata gagal diambil: tetap boleh lanjut dengan versi terdeteksi.
                loaderVersions = listOf(pinned)
                chosenLoaderVer = pinned
            }
        }
    }

    fun startInstall() {
        val hit = selectedHit
        if (hit == null) { installError = "Select a modpack first."; return }
        val ver = selectedVersion
        if (ver == null) { installError = "Select a modpack version first."; return }
        val mc = chosenMc
        if (mc.isNullOrBlank()) { installError = "This modpack version lists no Minecraft version."; return }
        val loader = chosenLoader
        if (loader == null) {
            installError = "This modpack version has no supported mod loader (Fabric/Quilt/Forge/NeoForge)."
            return
        }
        val loaderVer = chosenLoaderVer
        if (loaderVer.isNullOrBlank()) { installError = "Select a " + loaderLabelOf(loader) + " version first."; return }
        val mcEntry = mcEntries.firstOrNull { it.id == mc }
        if (mcEntry == null) {
            installError = "Minecraft $mc is not in the Mojang manifest yet" +
                (manifestError?.let { " (" + it + ")" } ?: " — retrying manifest load")
            if (mcEntries.isEmpty()) loadManifest()
            return
        }
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            runCatching { notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
        }
        step = 2; localPhase = "Preparing instance…"; installError = null
        scope.launch {
            try {
                var inst = created
                if (inst == null) {
                    val ram = MemoryGuard.recommendedHeapMb(MemoryGuard.inspect(context))
                    val instName = name.trim().ifBlank {
                        hit.title + " " + ver.version_number.ifBlank { ver.name }
                    }
                    inst = repo.create(
                        Instance(
                            id = "", name = instName, minecraftVersion = mc, loader = loader,
                            loaderVersion = loaderVer, allocatedRamMb = ram,
                            status = InstanceStatus.MENGUNDUH,
                        )
                    )
                    repo.ensureIsolationDirs(inst.id)
                    created = inst
                }
                val req = InstallRequest(
                    instanceId = inst.id,
                    versionId = mcEntry.id,
                    versionUrl = mcEntry.url,
                    versionType = mcEntry.type,
                    versionSha1 = mcEntry.sha1,
                    releaseTime = mcEntry.releaseTime,
                    loader = loader,
                    loaderVersion = loaderVer,
                    modpackProjectId = hit.project_id,
                    modpackTitle = hit.title,
                    modpackVersionId = ver.id,
                )
                installRequest = req
                localPhase = ""
                MinecraftDownloadService.start(context, req)
            } catch (e: Exception) {
                installError = "Failed to start download: " + (e.message ?: "unknown error")
                localPhase = "Stopped due to an error."
            }
        }
    }


    fun startImportInstall() {
        val info = importInfo
        val file = importFile
        if (info == null || file == null || !file.isFile) {
            installError = "Import file is missing. Pick the file again."
            return
        }
        val mc = chosenMc
        if (mc.isNullOrBlank()) { installError = "Select a Minecraft version first."; return }
        val loader = chosenLoader
        if (loader == null || loader == LoaderType.VANILLA) {
            installError = "Select a mod loader (Fabric/Quilt/Forge/NeoForge) first."
            return
        }
        val loaderVer = chosenLoaderVer
        if (loaderVer.isNullOrBlank()) { installError = "Select a " + loaderLabelOf(loader) + " version first."; return }
        val mcEntry = mcEntries.firstOrNull { it.id == mc }
        if (mcEntry == null) {
            installError = "Minecraft " + mc + " is not in the Mojang manifest yet" +
                (manifestError?.let { " (" + it + ")" } ?: " — retrying manifest load")
            if (mcEntries.isEmpty()) loadManifest()
            return
        }
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            runCatching { notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
        }
        step = 2; localPhase = "Preparing instance…"; installError = null
        scope.launch {
            try {
                var inst = created
                if (inst == null) {
                    val ram = MemoryGuard.recommendedHeapMb(MemoryGuard.inspect(context))
                    val instName = name.trim().ifBlank { info.name }
                    inst = repo.create(
                        Instance(
                            id = "", name = instName, minecraftVersion = mc, loader = loader,
                            loaderVersion = loaderVer, allocatedRamMb = ram,
                            status = InstanceStatus.MENGUNDUH,
                        )
                    )
                    repo.ensureIsolationDirs(inst.id)
                    created = inst
                }
                val req = InstallRequest(
                    instanceId = inst.id,
                    versionId = mcEntry.id,
                    versionUrl = mcEntry.url,
                    versionType = mcEntry.type,
                    versionSha1 = mcEntry.sha1,
                    releaseTime = mcEntry.releaseTime,
                    loader = loader,
                    loaderVersion = loaderVer,
                    modpackProjectId = null,
                    modpackTitle = info.name,
                    modpackVersionId = null,
                    localModpackPath = file.absolutePath,
                    localModpackFormat = info.format.name,
                )
                installRequest = req
                localPhase = ""
                MinecraftDownloadService.start(context, req)
            } catch (e: Exception) {
                installError = "Failed to start download: " + (e.message ?: "unknown error")
                localPhase = "Stopped due to an error."
            }
        }
    }

    LaunchedEffect(Unit) {
        loadManifest()
        // Tampilkan modpack terpopuler langsung saat dialog dibuka.
        runSearch()
    }

    val hit = selectedHit
    val packMcOptions = remember(versions) {
        sortVersionsDesc(versions.flatMap { it.game_versions })
    }
    val packLoaderOptions = remember(versions) {
        versions.flatMap { it.loaders }.map { it.lowercase() }.filter { it in MODPACK_LOADERS }.distinct()
    }
    val shownVersions = remember(versions, packMcFilter, packLoaderFilter) {
        versions.filter { v ->
            val mcOk = packMcFilter == null || v.game_versions.any { it == packMcFilter }
            val loaderOk = packLoaderFilter == null || v.loaders.any { it.equals(packLoaderFilter, true) }
            mcOk && loaderOk
        }
    }
    val chosenMcEntry = remember(mcEntries, chosenMc) { mcEntries.firstOrNull { it.id == chosenMc } }
    val availableLoaders = remember(selectedVersion?.id) {
        (selectedVersion?.loaders ?: emptyList()).mapNotNull { loaderTypeFor(it) }.distinct()
    }

    Dialog(
        onDismissRequest = { closeDialog() },
        properties = DialogProperties(dismissOnBackPress = true, dismissOnClickOutside = true, usePlatformDefaultWidth = false),
    ) {
        Card(
            modifier = modifier.width(640.dp).fillMaxWidth(0.72f).fillMaxHeight(0.86f),
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.98f)),
            border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary),
        ) {
            Column(Modifier.padding(14.dp).verticalScroll(rememberScrollState())) {
                // ── Header ──
                Row(verticalAlignment = Alignment.CenterVertically) {
                    MinimalIcon(MinimalIconKind.PACKAGE, Modifier.size(20.dp), MaterialTheme.colorScheme.onSurface)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        when (step) {
                            0 -> "Install Modpack"
                            1 -> "Configure Modpack"
                            3 -> "Import Modpack"
                            else -> "Installing Modpack"
                        },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(Modifier.weight(1f))
                    IconButton(onClick = { closeDialog() }) {
                        MinimalIcon(MinimalIconKind.CLOSE, Modifier.size(18.dp), MaterialTheme.colorScheme.onSurface)
                    }
                }
                Spacer(Modifier.height(4.dp))
                // Indikator langkah 1-2-3
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    val stepLabels = if (step == 3) listOf("1. Pick file", "2. Version & loader", "3. Install") else listOf("1. Pick pack", "2. Version & loader", "3. Install")
                    val stepIndex = if (step == 3) 1 else step
                    stepLabels.forEachIndexed { idx, label ->
                        val active = idx == stepIndex
                        val done = idx < stepIndex
                        Text(
                            label,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                            color = when {
                                active -> MaterialTheme.colorScheme.primary
                                done -> MaterialTheme.colorScheme.onSurface
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                        if (idx < 2) Text("›", style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Spacer(Modifier.height(10.dp))

                if (step == 0) {
                    // ════ LANGKAH 1: CARI & PILIH MODPACK ════
                    // Impor file modpack dari penyimpanan perangkat
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.98f)
                        ),
                    ) {
                        Column(Modifier.padding(10.dp)) {
                            Text("IMPORT MODPACK FILE", style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
                            Spacer(Modifier.height(2.dp))
                            Text("Supported: .mrpack (Modrinth), CurseForge modpack .zip, MultiMC / Prism export .zip, or a plain mods/ .zip.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.height(6.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                OutlinedButton(
                                    onClick = { runCatching { importLauncher.launch(arrayOf("*/*")) } },
                                    enabled = !importing,
                                ) {
                                    if (importing) Text("Reading file…")
                                    else IconLabel(MinimalIconKind.DOWNLOAD, "Import file", tint = MaterialTheme.colorScheme.onSurface)
                                }
                                Spacer(Modifier.width(8.dp))
                                Text("Pick a modpack file from storage",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            importError?.let {
                                Spacer(Modifier.height(4.dp))
                                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = query,
                            onValueChange = { query = it },
                            modifier = Modifier.weight(1f),
                            label = { Text("Search modpacks (e.g. RLCraft, Better MC, Create)") },
                            singleLine = true,
                            enabled = !searching,
                        )
                        Spacer(Modifier.width(6.dp))
                        Button(onClick = { runSearch() }, enabled = !searching) {
                            if (searching) Text("Searching…")
                            else IconLabel(MinimalIconKind.SEARCH, "Search", tint = MaterialTheme.colorScheme.onPrimary)
                        }
                    }
                    Spacer(Modifier.height(6.dp))

                    // Filter loader
                    Text("MOD LOADER", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface)
                    Spacer(Modifier.height(3.dp))
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        FilterChip(selected = browseLoader == null, onClick = {
                            if (browseLoader != null) { browseLoader = null; runSearch() }
                        }, label = { Text("Any") })
                        MODPACK_LOADERS.forEach { key ->
                            FilterChip(selected = browseLoader == key, onClick = {
                                browseLoader = key
                                runSearch()
                            }, label = { Text(key.replaceFirstChar { it.uppercase() }) })
                        }
                    }
                    Spacer(Modifier.height(4.dp))

                    // Filter versi Minecraft (dari manifest resmi Mojang)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("MINECRAFT VERSION", style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
                        Spacer(Modifier.width(8.dp))
                        Box {
                            OutlinedButton(onClick = { showMcMenu = true }, enabled = !searching) {
                                Text(browseMc ?: "Any version")
                                Spacer(Modifier.width(4.dp))
                                MinimalIcon(MinimalIconKind.CHEVRON_DOWN, Modifier.size(14.dp), MaterialTheme.colorScheme.onSurface)
                            }
                            DropdownMenu(expanded = showMcMenu, onDismissRequest = { showMcMenu = false }) {
                                DropdownMenuItem(
                                    text = { Text("Any version", fontWeight = FontWeight.Bold) },
                                    onClick = {
                                        showMcMenu = false
                                        if (browseMc != null) { browseMc = null; runSearch() }
                                    },
                                )
                                if (loadingManifest && mcEntries.isEmpty()) {
                                    DropdownMenuItem(text = { Text("Loading Mojang versions…") }, onClick = {}, enabled = false)
                                }
                                mcEntries.take(80).forEach { entry ->
                                    DropdownMenuItem(
                                        text = {
                                            Column {
                                                Text(entry.id, fontWeight = if (entry.id == browseMc) FontWeight.Bold else FontWeight.Normal)
                                                Text(entry.type, style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                                            }
                                        },
                                        onClick = {
                                            showMcMenu = false
                                            browseMc = entry.id
                                            runSearch()
                                        },
                                    )
                                }
                            }
                        }
                        if (browseMc != null) {
                            Spacer(Modifier.width(6.dp))
                            TextButton(onClick = { browseMc = null; runSearch() }, enabled = !searching) { Text("Clear") }
                        }
                    }
                    manifestError?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                    Spacer(Modifier.height(4.dp))
                    searchError?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                    if (searched && searchError == null) {
                        Text(
                            when {
                                totalHits == 0 -> "No modpacks match these filters."
                                results.size < totalHits -> totalHits.toString() + " modpacks found · showing " + results.size
                                else -> totalHits.toString() + " modpacks found."
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.height(6.dp))

                    if (searching && results.isEmpty()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Searching Modrinth…", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    if (results.isNotEmpty()) {
                        LazyColumn(
                            Modifier.fillMaxWidth().heightIn(max = 300.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            items(results, key = { it.project_id }) { item ->
                                ModpackHitCard(item, onClick = { openConfigure(item) })
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (results.size < totalHits) {
                                OutlinedButton(onClick = { loadMore() }, enabled = !loadingMore && !searching) {
                                    if (loadingMore) Text("Loading…") else Text("Load more (" + (totalHits - results.size) + " more)")
                                }
                            }
                            Spacer(Modifier.weight(1f))
                            Text("Source: Modrinth · internet required",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                } else if (step == 1 && hit != null) {
                    // ════ LANGKAH 2: PILIH VERSI MODPACK, MINECRAFT, MODLOADER ════
                    OutlinedButton(onClick = {
                        if (versions.isNotEmpty() || loadingVersions) { /* nanti */ }
                        step = 0
                        installError = null
                    }) { IconLabel(MinimalIconKind.BACK, "Change modpack", tint = MaterialTheme.colorScheme.onSurface) }
                    Spacer(Modifier.height(6.dp))

                    // Kartu identitas modpack terpilih
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.98f)
                        ),
                    ) {
                        Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                            ModpackIcon(hit, 52.dp)
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(hit.title, style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
                                if (hit.author.isNotBlank()) {
                                    Text("by " + hit.author, style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                if (hit.description.isNotBlank()) {
                                    Text(hit.description.replace("\n", " ").take(220),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 3,
                                        overflow = TextOverflow.Ellipsis)
                                }
                                Text(fmtDownloads(hit.downloads) + " downloads · " + versions.size + " versions",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                    Spacer(Modifier.height(10.dp))

                    if (loadingVersions) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Loading modpack versions from Modrinth…", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    } else if (versionsError != null) {
                        Text(versionsError ?: "", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error)
                        Spacer(Modifier.height(4.dp))
                        OutlinedButton(onClick = { openConfigure(hit) }) {
                            IconLabel(MinimalIconKind.REFRESH, "Retry", tint = MaterialTheme.colorScheme.onSurface)
                        }
                    } else if (versions.isEmpty()) {
                        Text("This modpack has no published versions on Modrinth.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        // -- Filter versi modpack: versi MC + loader --
                        Text("FILTER VERSIONS", style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
                        Spacer(Modifier.height(3.dp))
                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("MC:", style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            FilterChip(selected = packMcFilter == null, onClick = { packMcFilter = null },
                                label = { Text("All") })
                            packMcOptions.take(24).forEach { mc ->
                                FilterChip(selected = packMcFilter == mc, onClick = {
                                    packMcFilter = if (packMcFilter == mc) null else mc
                                }, label = { Text(mc) })
                            }
                        }
                        Spacer(Modifier.height(3.dp))
                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("Loader:", style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            FilterChip(selected = packLoaderFilter == null, onClick = { packLoaderFilter = null },
                                label = { Text("All") })
                            packLoaderOptions.forEach { key ->
                                FilterChip(selected = packLoaderFilter == key, onClick = {
                                    packLoaderFilter = if (packLoaderFilter == key) null else key
                                }, label = { Text(loaderLabelOf(loaderTypeFor(key) ?: LoaderType.VANILLA)) })
                            }
                        }
                        Spacer(Modifier.height(6.dp))

                        // -- Daftar versi modpack --
                        Text("MODPACK VERSION (" + shownVersions.size + ")",
                            style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface)
                        Spacer(Modifier.height(4.dp))
                        if (shownVersions.isEmpty()) {
                            Text("No modpack version matches these filters.",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        } else {
                            LazyColumn(
                                Modifier.fillMaxWidth().heightIn(max = 168.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                items(shownVersions, key = { it.id }) { v ->
                                    ModpackVersionCard(
                                        version = v,
                                        selected = selectedVersion?.id == v.id,
                                        onClick = { selectVersion(v) },
                                    )
                                }
                            }
                        }

                        Spacer(Modifier.height(10.dp))

                        // -- Detail versi terpilih: Minecraft version + modloader --
                        val selVer = selectedVersion
                        if (selVer == null) {
                            Text("Select a modpack version above to choose Minecraft version and mod loader.",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        } else {
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(14.dp),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)),
                                colors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.98f)
                                ),
                            ) {
                                Column(Modifier.padding(10.dp)) {
                                    Text("MINECRAFT VERSION", style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
                                    Spacer(Modifier.height(3.dp))
                                    val mcs = sortVersionsDesc(selVer.game_versions)
                                    if (mcs.isEmpty()) {
                                        Text("This modpack version lists no Minecraft version.",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.error)
                                    } else {
                                        Row(
                                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                                        ) {
                                            mcs.forEach { mcOption ->
                                                FilterChip(
                                                    selected = chosenMc == mcOption,
                                                    onClick = { chosenMc = mcOption; installError = null },
                                                    label = { Text(mcOption) },
                                                )
                                            }
                                        }
                                        if (chosenMcEntry == null) {
                                            Text(
                                                if (loadingManifest) "Loading Mojang version " + (chosenMc ?: "") + "…"
                                                else manifestError ?: "Minecraft " + (chosenMc ?: "-") + " is not in the Mojang manifest.",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = if (chosenMcEntry == null && !loadingManifest) MaterialTheme.colorScheme.error
                                                else MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                            if (manifestError != null) {
                                                TextButton(onClick = { loadManifest() }) { Text("Retry manifest") }
                                            }
                                        }
                                    }
                                    Spacer(Modifier.height(8.dp))

                                    Text("MOD LOADER", style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
                                    Spacer(Modifier.height(3.dp))
                                    if (availableLoaders.isEmpty()) {
                                        Text("This modpack version only supports loaders that are not available here: " +
                                            selVer.loaders.joinToString(", "),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.error)
                                    } else {
                                        Row(
                                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                                        ) {
                                            availableLoaders.forEach { lt ->
                                                FilterChip(
                                                    selected = chosenLoader == lt,
                                                    onClick = { chosenLoader = lt; installError = null },
                                                    label = { Text(loaderLabelOf(lt)) },
                                                )
                                            }
                                        }
                                        if (chosenLoader == LoaderType.FORGE || chosenLoader == LoaderType.NEOFORGE) {
                                            Text("Forge/NeoForge installer processors are not run on Android — " +
                                                "Forge/NeoForge modpacks may fail at startup. Fabric or Quilt is recommended.",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.error)
                                        }
                                    }
                                    Spacer(Modifier.height(8.dp))

                                    if (chosenLoader != null && chosenLoader != LoaderType.VANILLA && !chosenMc.isNullOrBlank()) {
                                        Text(loaderLabelOf(chosenLoader!!) + " VERSION",
                                            style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold,
                                            color = MaterialTheme.colorScheme.onSurface)
                                        Spacer(Modifier.height(3.dp))
                                        when {
                                            loadingLoader -> Row(verticalAlignment = Alignment.CenterVertically) {
                                                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                                                Spacer(Modifier.width(8.dp))
                                                Text("Fetching compatible " + loaderLabelOf(chosenLoader!!) + " versions…",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                                            }
                                            loaderError != null -> Text(loaderError ?: "",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.error)
                                            loaderVersions.isEmpty() -> Text(
                                                "No " + loaderLabelOf(chosenLoader!!) + " versions for Minecraft " +
                                                    (chosenMc ?: "-") + " in official metadata.",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.error)
                                            else -> LazyColumn(
                                                Modifier.fillMaxWidth().heightIn(max = 110.dp),
                                                verticalArrangement = Arrangement.spacedBy(4.dp),
                                            ) {
                                                items(loaderVersions, key = { it }) { lv ->
                                                    val isSel = lv == chosenLoaderVer
                                                    Card(
                                                        onClick = { chosenLoaderVer = lv },
                                                        shape = RoundedCornerShape(10.dp),
                                                        border = if (isSel) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
                                                        colors = CardDefaults.cardColors(
                                                            containerColor = if (isSel) MaterialTheme.colorScheme.primaryContainer
                                                            else MaterialTheme.colorScheme.surface.copy(alpha = 0.98f)
                                                        ),
                                                    ) {
                                                        Row(
                                                            Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                                            verticalAlignment = Alignment.CenterVertically,
                                                        ) {
                                                            if (isSel) {
                                                                MinimalIcon(MinimalIconKind.CHECK, Modifier.size(14.dp),
                                                                    MaterialTheme.colorScheme.onPrimaryContainer)
                                                                Spacer(Modifier.width(4.dp))
                                                            }
                                                            Text(lv, style = MaterialTheme.typography.bodyMedium,
                                                                fontWeight = FontWeight.Bold,
                                                                color = if (isSel) MaterialTheme.colorScheme.onPrimaryContainer
                                                                else MaterialTheme.colorScheme.onSurface)
                                                            if (lv == loaderVersions.firstOrNull()) {
                                                                Spacer(Modifier.width(6.dp))
                                                                Text("latest", style = MaterialTheme.typography.labelSmall,
                                                                    color = MaterialTheme.colorScheme.primary)
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            Spacer(Modifier.height(10.dp))

                            // -- Nama instance + ringkasan + CONFIRM --
                            OutlinedTextField(
                                value = name,
                                onValueChange = { name = it; nameEdited = true },
                                modifier = Modifier.fillMaxWidth(),
                                label = { Text("Instance name") },
                                singleLine = true,
                            )
                            Spacer(Modifier.height(6.dp))
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(12.dp),
                                colors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.98f)
                                ),
                            ) {
                                Column(Modifier.padding(10.dp)) {
                                    Text("SUMMARY", style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
                                    Spacer(Modifier.height(2.dp))
                                    Text("Modpack: " + hit.title + " " + selVer.version_number.ifBlank { selVer.name },
                                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
                                    Text("Minecraft: " + (chosenMc ?: "-") + " · Loader: " +
                                        (chosenLoader?.let { loaderLabelOf(it) + " " + (chosenLoaderVer ?: "(pick version)") } ?: "-"),
                                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
                                    Text("Installs Minecraft " + (chosenMc ?: "-") + " + loader + modpack " +
                                        "(.mrpack: mods, resourcepacks, configs & overrides extracted into the instance game folder).",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                            installError?.let {
                                Spacer(Modifier.height(4.dp))
                                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                            }
                            Spacer(Modifier.height(8.dp))
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = { startInstall() },
                                    enabled = selectedVersion != null && chosenMcEntry != null &&
                                        chosenLoader != null && !chosenLoaderVer.isNullOrBlank() && !loadingLoader,
                                    modifier = Modifier.weight(1f),
                                ) { Text("INSTALL MODPACK", fontWeight = FontWeight.Bold) }
                                OutlinedButton(onClick = onDismiss) { Text("Cancel") }
                            }
                        }
                    }
                } else if (step == 3 && importInfo != null && importFile != null) {
                    val info = importInfo
                    if (info != null) {
                        OutlinedButton(onClick = {
                            clearImport()
                            step = 0
                            installError = null
                        }) { IconLabel(MinimalIconKind.BACK, "Cancel import", tint = MaterialTheme.colorScheme.onSurface) }
                        Spacer(Modifier.height(6.dp))

                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.98f)
                            ),
                        ) {
                            Column(Modifier.padding(10.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    MinimalIcon(MinimalIconKind.PACKAGE, Modifier.size(16.dp), MaterialTheme.colorScheme.primary)
                                    Spacer(Modifier.width(6.dp))
                                    Text(info.format.label, style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                                }
                                Spacer(Modifier.height(2.dp))
                                Text(info.name, style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
                                if (info.summary.isNotBlank()) {
                                    Text(info.summary.replace("\n", " ").take(220),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 3,
                                        overflow = TextOverflow.Ellipsis)
                                }
                                Text(info.contentEntries.toString() + " content file(s) detected in the archive",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        info.notes.forEach { note ->
                            Spacer(Modifier.height(4.dp))
                            Row(verticalAlignment = Alignment.Top) {
                                MinimalIcon(MinimalIconKind.WARNING, Modifier.size(14.dp), MaterialTheme.colorScheme.error)
                                Spacer(Modifier.width(6.dp))
                                Text(note, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                            }
                        }
                        Spacer(Modifier.height(10.dp))

                        Text("MINECRAFT VERSION", style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
                        Spacer(Modifier.height(3.dp))
                        val detectedMc = info.mcVersion
                        if (!detectedMc.isNullOrBlank()) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(detectedMc, style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
                                Spacer(Modifier.width(8.dp))
                                Text("detected from file", style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (chosenMcEntry == null) {
                                Text(
                                    if (loadingManifest) "Loading Mojang version " + detectedMc + "…"
                                    else manifestError ?: "Minecraft " + detectedMc + " is not in the Mojang manifest.",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (!loadingManifest) MaterialTheme.colorScheme.error
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (manifestError != null) {
                                    TextButton(onClick = { loadManifest() }) { Text("Retry manifest") }
                                }
                            }
                        } else {
                            Box {
                                OutlinedButton(onClick = { showMcMenu = true }, enabled = !loadingManifest) {
                                    Text(chosenMc ?: "Select Minecraft version")
                                    Spacer(Modifier.width(4.dp))
                                    MinimalIcon(MinimalIconKind.CHEVRON_DOWN, Modifier.size(14.dp), MaterialTheme.colorScheme.onSurface)
                                }
                                DropdownMenu(expanded = showMcMenu, onDismissRequest = { showMcMenu = false }) {
                                    if (loadingManifest && mcEntries.isEmpty()) {
                                        DropdownMenuItem(text = { Text("Loading Mojang versions…") }, onClick = {}, enabled = false)
                                    }
                                    mcEntries.take(120).forEach { entry ->
                                        DropdownMenuItem(
                                            text = {
                                                Column {
                                                    Text(entry.id, fontWeight = if (entry.id == chosenMc) FontWeight.Bold else FontWeight.Normal)
                                                    Text(entry.type, style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                                }
                                            },
                                            onClick = { showMcMenu = false; chosenMc = entry.id; installError = null },
                                        )
                                    }
                                }
                            }
                            manifestError?.let {
                                Spacer(Modifier.height(2.dp))
                                Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                            }
                        }
                        Spacer(Modifier.height(10.dp))

                        Text("MOD LOADER", style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
                        Spacer(Modifier.height(3.dp))
                        val detectedLoader = chosenLoader
                        if (!info.loaderKey.isNullOrBlank() && detectedLoader != null) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(loaderLabelOf(detectedLoader), style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
                                Spacer(Modifier.width(8.dp))
                                Text("detected from file", style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        } else {
                            Row(
                                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                listOf(LoaderType.FABRIC, LoaderType.QUILT, LoaderType.FORGE, LoaderType.NEOFORGE).forEach { lt ->
                                    FilterChip(
                                        selected = chosenLoader == lt,
                                        onClick = { chosenLoader = lt; installError = null },
                                        label = { Text(loaderLabelOf(lt)) },
                                    )
                                }
                            }
                        }
                        if (detectedLoader == LoaderType.FORGE || detectedLoader == LoaderType.NEOFORGE) {
                            Text("Forge/NeoForge installer processors are not run on Android — " +
                                "Forge/NeoForge modpacks may fail at startup. Fabric or Quilt is recommended.",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.error)
                        }
                        Spacer(Modifier.height(8.dp))

                        if (chosenLoader != null && chosenLoader != LoaderType.VANILLA && !chosenMc.isNullOrBlank()) {
                            Text(loaderLabelOf(chosenLoader!!) + " VERSION",
                                style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface)
                            Spacer(Modifier.height(3.dp))
                            when {
                                loadingLoader -> Row(verticalAlignment = Alignment.CenterVertically) {
                                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                                    Spacer(Modifier.width(8.dp))
                                    Text("Fetching compatible " + loaderLabelOf(chosenLoader!!) + " versions…",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                loaderError != null && loaderVersions.isEmpty() -> Text(loaderError ?: "",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error)
                                loaderVersions.isEmpty() -> Text(
                                    "No " + loaderLabelOf(chosenLoader!!) + " versions for Minecraft " +
                                        (chosenMc ?: "-") + " in official metadata.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error)
                                else -> {
                                    if (loaderError != null) {
                                        Text(loaderError ?: "", style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.error)
                                        Spacer(Modifier.height(2.dp))
                                    }
                                    LazyColumn(
                                        Modifier.fillMaxWidth().heightIn(max = 110.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        items(loaderVersions, key = { it }) { lv ->
                                            val isSel = lv == chosenLoaderVer
                                            Card(
                                                onClick = { chosenLoaderVer = lv; installError = null },
                                                shape = RoundedCornerShape(10.dp),
                                                border = if (isSel) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
                                                colors = CardDefaults.cardColors(
                                                    containerColor = if (isSel) MaterialTheme.colorScheme.primaryContainer
                                                    else MaterialTheme.colorScheme.surface.copy(alpha = 0.98f)
                                                ),
                                            ) {
                                                Row(
                                                    Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                ) {
                                                    if (isSel) {
                                                        MinimalIcon(MinimalIconKind.CHECK, Modifier.size(14.dp),
                                                            MaterialTheme.colorScheme.onPrimaryContainer)
                                                        Spacer(Modifier.width(4.dp))
                                                    }
                                                    Text(lv, style = MaterialTheme.typography.bodyMedium,
                                                        fontWeight = FontWeight.Bold,
                                                        color = if (isSel) MaterialTheme.colorScheme.onPrimaryContainer
                                                        else MaterialTheme.colorScheme.onSurface)
                                                    if (lv == info.loaderVersion || (info.loaderVersion.isNullOrBlank() && lv == loaderVersions.firstOrNull())) {
                                                        Spacer(Modifier.width(6.dp))
                                                        Text(if (lv == info.loaderVersion) "detected" else "latest",
                                                            style = MaterialTheme.typography.labelSmall,
                                                            color = MaterialTheme.colorScheme.primary)
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(10.dp))

                        OutlinedTextField(
                            value = name,
                            onValueChange = { name = it; nameEdited = true },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text("Instance name") },
                            singleLine = true,
                        )
                        Spacer(Modifier.height(6.dp))
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.98f)
                            ),
                        ) {
                            Column(Modifier.padding(10.dp)) {
                                Text("SUMMARY", style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
                                Spacer(Modifier.height(2.dp))
                                Text("File: " + (importFile?.name ?: "-") + " (" + info.format.label + ")",
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
                                Text("Minecraft: " + (chosenMc ?: "-") + " · Loader: " +
                                    (chosenLoader?.let { loaderLabelOf(it) + " " + (chosenLoaderVer ?: "(pick version)") } ?: "-"),
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
                                Text("Installs official Minecraft " + (chosenMc ?: "-") + " + loader, then imports the " +
                                    "pack content (mods, configs, resourcepacks, overrides) into the instance game folder.",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        installError?.let {
                            Spacer(Modifier.height(4.dp))
                            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        }
                        Spacer(Modifier.height(8.dp))
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = { startImportInstall() },
                                enabled = chosenMcEntry != null &&
                                    chosenLoader != null && chosenLoader != LoaderType.VANILLA &&
                                    !chosenLoaderVer.isNullOrBlank() && !loadingLoader,
                                modifier = Modifier.weight(1f),
                            ) { Text("INSTALL MODPACK", fontWeight = FontWeight.Bold) }
                            OutlinedButton(onClick = {
                                clearImport()
                                step = 0
                                installError = null
                            }) { Text("Cancel") }
                        }
                    }
                } else {
                    // ════ LANGKAH 3: UNDUH & PASANG (foreground service) ════
                    val phase = when {
                        live?.done == true -> "Done — modpack instance installed."
                        live != null && live.phase.isNotBlank() -> live.phase
                        localPhase.isNotBlank() -> localPhase
                        else -> "Preparing download…"
                    }
                    val progress = live?.progress ?: -1f
                    val running = live?.running == true
                    val err = installError ?: live?.error
                    val activeInstanceId = created?.id
                    LaunchedEffect(live?.done, activeInstanceId) {
                        if (live?.done == true && activeInstanceId != null) {
                            importFile?.let { f -> runCatching { if (f.exists()) f.delete() } }
                            importFile = null
                            val doneInst = repo.get(activeInstanceId)
                            if (doneInst != null) onDone(doneInst)
                        }
                    }
                    if (hit != null) {
                        Text(hit.title + (selectedVersion?.let { " " + it.version_number.ifBlank { it.name } } ?: ""),
                            style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface)
                    } else if (importInfo != null) {
                        Text(importInfo?.name.orEmpty(),
                            style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface)
                    }
                    Text(phase, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
                    Spacer(Modifier.height(6.dp))
                    if (progress >= 0f) LinearProgressIndicator(progress = { progress }, Modifier.fillMaxWidth())
                    else LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (progress >= 0f) {
                        Text((progress * 100).toInt().toString() + "%", style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    err?.let {
                        Spacer(Modifier.height(6.dp))
                        Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        when {
                            running -> OutlinedButton(onClick = { InstanceDownloader.cancel() }) { Text("Cancel download") }
                            created != null && live?.done != true -> Button(onClick = {
                                if (importInfo != null) startImportInstall() else startInstall()
                            }) { Text("Resume / Retry") }
                            else -> {}
                        }
                        OutlinedButton(onClick = { closeDialog() }) { Text("Close") }
                    }
                    Spacer(Modifier.height(4.dp))
                    Text("Downloads run in the background (progress notification) — you may close the dialog or minimize the app. " +
                        "Cancelling keeps .part files so downloads can resume (HTTP Range).",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun ModpackIcon(hit: ModSearchHit, size: androidx.compose.ui.unit.Dp) {
    Box(
        Modifier.size(size).clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center,
    ) {
        if (!hit.icon_url.isNullOrBlank()) {
            AsyncImage(
                model = hit.icon_url,
                contentDescription = "Icon " + hit.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Text(hit.title.take(1).uppercase(), fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun ModpackHitCard(hit: ModSearchHit, onClick: () -> Unit) {
    Card(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.98f)),
    ) {
        Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            ModpackIcon(hit, 48.dp)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(hit.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface, maxLines = 1,
                        overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    if (hit.author.isNotBlank()) {
                        Spacer(Modifier.width(6.dp))
                        Text("by " + hit.author, style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
                            overflow = TextOverflow.Ellipsis)
                    }
                }
                if (hit.description.isNotBlank()) {
                    Text(hit.description.replace("\n", " "), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2,
                        overflow = TextOverflow.Ellipsis)
                }
                Spacer(Modifier.height(2.dp))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    val loaders = hit.categories.filter { it in MODPACK_LOADERS }
                    loaders.take(3).forEach { key ->
                        Text(loaderLabelOf(loaderTypeFor(key) ?: LoaderType.VANILLA),
                            style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary)
                    }
                    val mcList = sortVersionsDesc(hit.versions)
                    if (mcList.isNotEmpty()) {
                        Text(
                            "· MC " + mcList.take(2).joinToString(", ") + if (mcList.size > 2) " +" + (mcList.size - 2) else "",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text("· " + fmtDownloads(hit.downloads) + " download",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Spacer(Modifier.width(8.dp))
            MinimalIcon(MinimalIconKind.EXPAND, Modifier.size(16.dp), MaterialTheme.colorScheme.onSurface)
        }
    }
}

@Composable
private fun ModpackVersionCard(version: ModVersion, selected: Boolean, onClick: () -> Unit) {
    val mrpack = version.files.firstOrNull { it.filename.endsWith(".mrpack", true) } ?: version.files.firstOrNull()
    val loaders = version.loaders.mapNotNull { loaderTypeFor(it) }.distinct()
    Card(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        border = if (selected) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
        colors = CardDefaults.cardColors(
            containerColor = if (selected) MaterialTheme.colorScheme.primaryContainer
            else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.98f)
        ),
    ) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
            if (selected) {
                MinimalIcon(MinimalIconKind.CHECK, Modifier.size(15.dp), MaterialTheme.colorScheme.onPrimaryContainer)
                Spacer(Modifier.width(6.dp))
            }
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        version.version_number.ifBlank { version.name }.ifBlank { version.id },
                        style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold,
                        color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                    )
                    if (version.version_type.isNotBlank() && version.version_type != "release") {
                        Text(version.version_type, style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.error)
                    }
                    if (version.date_published.length >= 10) {
                        Text(version.date_published.take(10), style = MaterialTheme.typography.labelSmall,
                            color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (version.name.isNotBlank() && version.name != version.version_number) {
                    Text(version.name, style = MaterialTheme.typography.labelSmall,
                        color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text(
                    "MC " + sortVersionsDesc(version.game_versions).joinToString(", ") +
                        (if (loaders.isNotEmpty()) " · " + loaders.joinToString("/") { loaderLabelOf(it) } else "") +
                        (mrpack?.let { " · " + fmtSizeMb(it.size) } ?: "") +
                        (if (version.downloads > 0) " · " + fmtDownloads(version.downloads) + " download" else ""),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
