package com.axel.launcher.feature.instance

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import coil.compose.AsyncImage
import com.axel.launcher.core.memory.MemoryGuard
import com.axel.launcher.feature.launch.ModLoaderClient
import com.axel.launcher.feature.modrinth.ModSearchHit
import com.axel.launcher.feature.modrinth.ModrinthClient
import com.axel.launcher.feature.ui.IconLabel
import com.axel.launcher.feature.ui.MinimalIcon
import com.axel.launcher.feature.ui.MinimalIconKind
import com.axel.launcher.feature.launch.ModLoaderException
import com.axel.launcher.feature.minecraft.MojangClient
import com.axel.launcher.feature.minecraft.MojangVersionEntry
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CreateInstanceWizard(
    mojang: MojangClient,
    loaderClient: ModLoaderClient,
    modrinth: ModrinthClient,
    minecraftRoot: File,
    repo: InstanceRepository,
    onDone: (Instance) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var step by remember { mutableIntStateOf(0) }
    var versions by remember { mutableStateOf<List<MojangVersionEntry>>(emptyList()) }
    var loadingVersions by remember { mutableStateOf(false) }
    var versionError by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf("release") }
    var selected by remember { mutableStateOf<MojangVersionEntry?>(null) }
    var loaderChoice by remember { mutableStateOf(LoaderType.VANILLA) }
    var loaderVersions by remember { mutableStateOf<List<String>>(emptyList()) }
    var loadingLoader by remember { mutableStateOf(false) }
    var loaderError by remember { mutableStateOf<String?>(null) }
    var loaderVersionSelected by remember { mutableStateOf<String?>(null) }
    // Loader yang didukung versi Minecraft terpilih (null = masih diperiksa).
    // Loader yang tidak didukung/disembunyikan dari pilihan (mis. Fabric tidak ada
    // untuk MC 1.7.10); bila pemeriksaan gagal karena jaringan, opsi tetap tampil.
    var supportedLoaders by remember { mutableStateOf<Set<LoaderType>?>(null) }
    var checkingLoaders by remember { mutableStateOf(false) }
    var loaderCheckNote by remember { mutableStateOf<String?>(null) }
    var name by remember { mutableStateOf("") }
    var localPhase by remember { mutableStateOf("") }
    var installError by remember { mutableStateOf<String?>(null) }
    var created by remember { mutableStateOf<Instance?>(null) }
    var installRequest by remember { mutableStateOf<InstallRequest?>(null) }
    val downloadState by InstanceDownloader.state.collectAsState()
    val live = downloadState?.takeIf { installRequest != null && it.request == installRequest }
    // Izin notifikasi Android 13+ (opsional: unduhan tetap jalan walau ditolak).
    val notifPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }
    // Bagian Modpack (Modrinth) — pencarian + pilihan; opsional, kosong = tanpa modpack.
    var modpackQuery by remember { mutableStateOf("") }
    var modpackResults by remember { mutableStateOf<List<ModSearchHit>>(emptyList()) }
    var modpackSelected by remember { mutableStateOf<ModSearchHit?>(null) }
    var modpackLoading by remember { mutableStateOf(false) }
    var modpackError by remember { mutableStateOf<String?>(null) }
    fun searchModpacks() {
        modpackLoading = true; modpackError = null
        scope.launch {
            runCatching { modrinth.searchModpacks(modpackQuery, 10) }
                .onSuccess { r -> modpackResults = r.hits; modpackLoading = false }
                .onFailure { e -> modpackLoading = false; modpackError = "Failed to search modpacks: " + e.message }
        }
    }

    fun loadVersions() {
        loadingVersions = true; versionError = null
        scope.launch {
            runCatching { mojang.fetchManifest() }
                .onSuccess { m -> versions = m.versions; loadingVersions = false }
                .onFailure { e -> loadingVersions = false; versionError = "Failed to load Mojang manifest: " + e.message }
        }
    }
    LaunchedEffect(Unit) {
        // Bila masih ada unduhan latar belakang yang aktif (atau berhenti bisa
        // dilanjutkan), langsung tampilkan langkah unduh instance tersebut.
        val st = InstanceDownloader.state.value
        if (st != null && (st.running || (!st.done && (st.cancelled || st.error != null)))) {
            val inst = repo.get(st.request.instanceId)
            if (inst != null && (st.running || inst.status == InstanceStatus.MENGUNDUH)) {
                created = inst
                installRequest = st.request
                step = 3
            }
        }
        loadVersions()
    }

    LaunchedEffect(selected?.id) {
        val mc = selected
        if (mc == null) {
            supportedLoaders = null; checkingLoaders = false; loaderCheckNote = null
            return@LaunchedEffect
        }
        checkingLoaders = true
        supportedLoaders = null
        loaderCheckNote = null
        suspend fun check(block: suspend () -> Boolean): Result<Boolean> =
            runCatching { block() }.fold({ Result.success(it) }, { e ->
                // ModLoaderException = metadata resmi menjawab "tidak ada untuk versi ini".
                if (e is ModLoaderException) Result.success(false) else Result.failure(e)
            })
        val results: List<Pair<LoaderType, Result<Boolean>>> = coroutineScope {
            val fabric = async { check { mc.id in loaderClient.fabricGames() } }
            val quilt = async { check { mc.id in loaderClient.quiltGames() } }
            val forge = async { check { loaderClient.forgeVersionsFor(mc.id).isNotEmpty() } }
            val neo = async { check { loaderClient.neoForgeVersionsFor(mc.id).isNotEmpty() } }
            listOf(
                LoaderType.FABRIC to fabric.await(),
                LoaderType.QUILT to quilt.await(),
                LoaderType.FORGE to forge.await(),
                LoaderType.NEOFORGE to neo.await(),
            )
        }
        val unsupported = results.filter { it.second.getOrNull() == false }.map { it.first }.toSet()
        val failed = results.filter { it.second.isFailure }.map { it.first }
        val available = LoaderType.entries.filter { it == LoaderType.VANILLA || it !in unsupported }.toSet()
        supportedLoaders = available
        checkingLoaders = false
        loaderCheckNote = if (failed.isNotEmpty()) {
            "Failed to check " + failed.joinToString(", ") { it.name } +
                " (internet required) — the option is still shown and may not be supported by this version."
        } else null
        if (loaderChoice != LoaderType.VANILLA && loaderChoice !in available) {
            loaderChoice = LoaderType.VANILLA
            loaderVersions = emptyList()
            loaderVersionSelected = null
            loaderError = null
        }
    }

    fun loadLoaderVersions() {
        val mc = selected ?: return
        loadingLoader = true; loaderError = null; loaderVersions = emptyList(); loaderVersionSelected = null
        scope.launch {
            runCatching {
                when (loaderChoice) {
                    LoaderType.VANILLA -> emptyList()
                    LoaderType.FABRIC -> loaderClient.fabricLoaderVersions()
                    LoaderType.QUILT -> loaderClient.quiltLoaderVersions()
                    LoaderType.FORGE -> loaderClient.forgeVersionsFor(mc.id)
                    LoaderType.NEOFORGE -> loaderClient.neoForgeVersionsFor(mc.id)
                }
            }.onSuccess { list -> loaderVersions = list; loaderVersionSelected = list.firstOrNull(); loadingLoader = false }
            .onFailure { e ->
                loadingLoader = false
                loaderError = (e as? ModLoaderException)?.message ?: ("Failed to load " + loaderChoice.name + " versions: " + e.message)
            }
        }
    }

    fun startInstall() {
        val mc = selected
        if (mc == null) {
            // Wizard dibuka kembali saat unduhan latar belakang ada: lanjutkan dengan request yang sama.
            val req = installRequest
            if (req != null && created != null) {
                step = 3; localPhase = ""; installError = null
                runCatching { MinecraftDownloadService.start(context, req) }
                    .onFailure { e -> installError = "Failed to start download: " + (e.message ?: "unknown error") }
            }
            return
        }
        val loaderVer = if (loaderChoice == LoaderType.VANILLA) null else loaderVersionSelected
        if (loaderChoice != LoaderType.VANILLA && loaderVer.isNullOrBlank()) { installError = "Select a loader version first."; return }
        step = 3; localPhase = "Preparing instance…"; installError = null
        // Minta izin notifikasi di Android 13+ agar progres unduhan terlihat (opsional).
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            runCatching { notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
        }
        scope.launch {
            try {
                var inst = created
                if (inst == null) {
                    // RAM dipilih otomatis dari kapasitas perangkat (tidak diatur di popup ini).
                    val ram = MemoryGuard.recommendedHeapMb(MemoryGuard.inspect(context))
                    inst = repo.create(Instance(id = "", name = name.ifBlank { mc.id + " " + loaderChoice.name },
                        minecraftVersion = mc.id, loader = loaderChoice, loaderVersion = loaderVer,
                        allocatedRamMb = ram, status = InstanceStatus.MENGUNDUH))
                    repo.ensureIsolationDirs(inst.id)
                    created = inst
                }
                val req = InstallRequest(
                    instanceId = inst.id,
                    versionId = mc.id,
                    versionUrl = mc.url,
                    versionType = mc.type,
                    versionSha1 = mc.sha1,
                    releaseTime = mc.releaseTime,
                    loader = loaderChoice,
                    loaderVersion = loaderVer,
                    modpackProjectId = modpackSelected?.project_id,
                    modpackTitle = modpackSelected?.title,
                )
                installRequest = req
                localPhase = ""
                // Jalankan di foreground service agar tetap berjalan di latar belakang.
                MinecraftDownloadService.start(context, req)
            } catch (e: Exception) {
                installError = "Failed to start download: " + (e.message ?: "unknown error")
                localPhase = "Stopped due to an error."
            }
        }
    }

    // Popup tengah layar: form satu layar sesuai struktur menu:
    // tipe versi (release/beta/dll) -> versi -> loader -> modpack (Modrinth) -> CONFIRM.
    // Langkah unduh (step 3) tetap ditampilkan di layar yang sama setelah CONFIRM.
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(dismissOnBackPress = true, dismissOnClickOutside = true, usePlatformDefaultWidth = false),
    ) {
        Card(modifier = modifier.width(520.dp).fillMaxWidth(0.62f).fillMaxHeight(0.84f), shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.98f)),
            border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)) {
            Column(Modifier.padding(12.dp).verticalScroll(rememberScrollState())) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                MinimalIcon(MinimalIconKind.PLUS, Modifier.size(20.dp), MaterialTheme.colorScheme.onSurface)
                Spacer(Modifier.width(8.dp))
                Text("New Instance", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Spacer(Modifier.weight(1f))
                IconButton(onClick = onDismiss) { MinimalIcon(MinimalIconKind.CLOSE, Modifier.size(18.dp), MaterialTheme.colorScheme.onSurface) }
            }
            if (step < 3) {
                // -- 1) TIPE VERSI: release / snapshot / old_beta / old_alpha / semua --
                Text("VERSION TYPE", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface)
                Spacer(Modifier.height(4.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    listOf("release", "snapshot", "old_beta", "old_alpha", "all").forEach { f ->
                        FilterChip(selected = filter == f, onClick = { filter = f; selected = null },
                            label = { Text(when (f) { "all" -> "All"; "release" -> "Release"; "snapshot" -> "Snapshot"; "old_beta" -> "Old Beta"; else -> "Old Alpha" }) })
                    }
                }
                Spacer(Modifier.height(8.dp))

                // -- 2) VERSI MINECRAFT (pilihan) --
                Text("VERSION", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface)
                Spacer(Modifier.height(4.dp))
                OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), label = { Text("Search versions (e.g. 1.20.1)") }, singleLine = true)
                Spacer(Modifier.height(5.dp))
                versionError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (loadingVersions && versions.isEmpty()) {
                    Row { CircularProgressIndicator(Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Fetching Mojang manifest…") }
                } else if (versions.isEmpty()) {
                    Button(onClick = { loadVersions() }) { IconLabel(MinimalIconKind.REFRESH, "Load Mojang version list", tint = MaterialTheme.colorScheme.onPrimary) }
                } else {
                    val shown = remember(versions, query, filter) {
                        val base = if (filter == "all") versions else versions.filter { it.type == filter }
                        if (query.isBlank()) base else base.filter { it.id.contains(query.trim(), true) }
                    }
                    Text(shown.size.toString() + " versions · selected: " + (selected?.id ?: "-"),
                        style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
                    Spacer(Modifier.height(4.dp))
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 150.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        items(shown, key = { it.id }) { entry ->
                            val isSel = entry.id == selected?.id
                            val installed = mojang.installedClient(minecraftRoot, entry.id) != null
                            Card(onClick = { selected = entry; loaderVersionSelected = null; loadLoaderVersions() }, shape = RoundedCornerShape(10.dp),
                                border = if (isSel) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
                                colors = CardDefaults.cardColors(containerColor = if (isSel) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.98f))) {
                                Row(Modifier.padding(horizontal = 10.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                                    if (isSel) {
                                        MinimalIcon(
                                            MinimalIconKind.CHECK, Modifier.size(14.dp),
                                            MaterialTheme.colorScheme.onPrimaryContainer,
                                        )
                                        Spacer(Modifier.width(4.dp))
                                    }
                                    Text(entry.id, Modifier.weight(1f),
                                        style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold,
                                        color = if (isSel) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface)
                                    Text(entry.type + " · " + entry.releaseTime.take(10) + (if (installed) " · cached" else ""),
                                        style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium,
                                        color = if (isSel) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface)
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))

                // -- 3) LOADER (pilihan) --
                Text("LOADER", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface)
                Spacer(Modifier.height(4.dp))
                if (checkingLoaders && selected != null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                        Text("Checking loaders that support Minecraft " + selected?.id + "…",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                val loaderOptions = supportedLoaders?.let { avail ->
                    LoaderType.entries.filter { it == LoaderType.VANILLA || it in avail }
                } ?: listOf(LoaderType.VANILLA)
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp), modifier = Modifier.fillMaxWidth()) {
                    loaderOptions.forEach { lt ->
                        FilterChip(selected = loaderChoice == lt, onClick = { loaderChoice = lt; loaderVersionSelected = null; loadLoaderVersions() }, label = { Text(lt.name) })
                    }
                }
                if (!checkingLoaders && selected != null && loaderOptions.size == 1) {
                    Text("No official mod loader for Minecraft " + selected?.id + " — Vanilla only.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                loaderCheckNote?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                Spacer(Modifier.height(4.dp))
                if (loaderChoice != LoaderType.VANILLA && selected != null) {
                    loaderError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    if (loadingLoader) {
                        Row { CircularProgressIndicator(Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Fetching compatible " + loaderChoice.name + " versions…") }
                    } else if (loaderVersions.isEmpty()) {
                        Text("No " + loaderChoice.name + " versions for Minecraft " + (selected?.id ?: "-") + " in official metadata.")
                    } else {
                        Text("Compatible " + loaderChoice.name + " versions (" + loaderVersions.size + "):",
                            style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
                        Spacer(Modifier.height(4.dp))
                        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 120.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            items(loaderVersions, key = { it }) { v ->
                                val isSel = v == loaderVersionSelected
                                Card(onClick = { loaderVersionSelected = v }, shape = RoundedCornerShape(10.dp),
                                    border = if (isSel) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
                                    colors = CardDefaults.cardColors(containerColor = if (isSel) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.98f))) {
                                    Row(
                                        Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        if (isSel) {
                                            MinimalIcon(
                                                MinimalIconKind.CHECK, Modifier.size(14.dp),
                                                MaterialTheme.colorScheme.onPrimaryContainer,
                                            )
                                            Spacer(Modifier.width(4.dp))
                                        }
                                        Text(v,
                                            style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold,
                                            color = if (isSel) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface)
                                    }
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))

                // -- 4) MODPACK (Modrinth, opsional) --
                Text("MODPACK", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface)
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Source: Modrinth", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(6.dp))
                    Text("· instance game/mods", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Spacer(Modifier.height(4.dp))
                OutlinedTextField(modpackQuery, { modpackQuery = it }, Modifier.fillMaxWidth(),
                    label = { Text("Search modpacks (e.g. RLCraft, Better MC)") }, singleLine = true)
                Spacer(Modifier.height(5.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Button(onClick = { searchModpacks() }, enabled = !modpackLoading) { if (modpackLoading) Text("Searching…") else IconLabel(MinimalIconKind.SEARCH, "Search Modpacks", tint = MaterialTheme.colorScheme.onPrimary) }
                    if (modpackSelected != null) {
                        OutlinedButton(onClick = { modpackSelected = null }) { Text("Clear selection") }
                    }
                }
                modpackError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                Spacer(Modifier.height(4.dp))
                if (modpackResults.isNotEmpty()) {
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 168.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        items(modpackResults, key = { it.project_id }) { hit ->
                            val isSel = modpackSelected?.project_id == hit.project_id
                            Card(onClick = { modpackSelected = hit }, shape = RoundedCornerShape(10.dp),
                                border = if (isSel) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
                                colors = CardDefaults.cardColors(containerColor = if (isSel) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.98f))) {
                                Row(Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                    if (!hit.icon_url.isNullOrBlank()) {
                                        AsyncImage(
                                            model = hit.icon_url,
                                            contentDescription = "Icon " + hit.title,
                                            contentScale = ContentScale.Crop,
                                            modifier = Modifier.size(44.dp).clip(RoundedCornerShape(8.dp)),
                                        )
                                        Spacer(Modifier.width(8.dp))
                                    }
                                    Column(Modifier.weight(1f)) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            if (isSel) {
                                                MinimalIcon(
                                                    MinimalIconKind.CHECK, Modifier.size(14.dp),
                                                    MaterialTheme.colorScheme.onPrimaryContainer,
                                                )
                                                Spacer(Modifier.width(4.dp))
                                            }
                                            Text(hit.title,
                                                style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold,
                                                color = if (isSel) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface)
                                        }
                                        Text(hit.description.replace("\n", " ").take(160),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = if (isSel) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 2)
                                    }
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))

                // -- Nama & konfigurasi (ringkas, sebelum CONFIRM) --
                OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), label = { Text("Instance name") },
                    placeholder = { Text("e.g. Fabric 1.21.4") }, singleLine = true)
                Spacer(Modifier.height(5.dp))
                Spacer(Modifier.height(8.dp))

                // -- RINGKASAN + CONFIRM --
                Text("Summary: " + (selected?.id ?: "no version selected") + " · " + loaderChoice.name +
                    (loaderVersionSelected?.let { " " + it } ?: "") +
                    (modpackSelected?.let { " · modpack: " + it.title } ?: " · no modpack"),
                    style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.height(5.dp))
                Button(onClick = { startInstall() },
                    enabled = selected != null && (loaderChoice == LoaderType.VANILLA || loaderVersionSelected != null),
                    modifier = Modifier.fillMaxWidth()) {
                    Text("CONFIRM", fontWeight = FontWeight.Bold)
                }
            } else {
                // Langkah unduh setelah CONFIRM — berjalan di foreground service
                // (tetap jalan walau popup ditutup / aplikasi di latar belakang).
                val phase = when {
                    live?.done == true -> "Done — instance installed."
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
                        val doneInst = repo.get(activeInstanceId)
                        if (doneInst != null) onDone(doneInst)
                    }
                }
                Text(phase, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(6.dp))
                if (progress >= 0f) LinearProgressIndicator(progress = { progress }, Modifier.fillMaxWidth())
                else LinearProgressIndicator(Modifier.fillMaxWidth())
                if (progress >= 0f) Text((progress * 100).toInt().toString() + "%", style = MaterialTheme.typography.labelSmall)
                err?.let {
                    Spacer(Modifier.height(6.dp))
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    when {
                        running -> OutlinedButton(onClick = { InstanceDownloader.cancel() }) { Text("Cancel download") }
                        created != null && live?.done != true -> Button(onClick = { startInstall() }) { Text("Resume / Retry") }
                        else -> {}
                    }
                    OutlinedButton(onClick = onDismiss) { Text("Close") }
                }
                Text("Downloads run in the background (progress notification) — you may close the popup or minimize the app. Cancelling keeps .part files so downloads can resume (HTTP Range). Modpack .mrpack files are saved to game/modpacks/ for manual extraction.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            }
        }
    }
}

