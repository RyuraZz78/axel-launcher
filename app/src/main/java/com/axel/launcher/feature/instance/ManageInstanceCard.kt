package com.axel.launcher.feature.instance

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

private fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 MB"
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1024.0) String.format(Locale.US, "%.2f GB", mb / 1024.0)
    else if (mb >= 10.0) String.format(Locale.US, "%.0f MB", mb)
    else String.format(Locale.US, "%.1f MB", mb)
}

@Composable
private fun InfoPill(text: String) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f),
    ) {
        Text(text, Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
            style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun StatusPill(status: InstanceStatus) {
    val (label, container, content) = when (status) {
        InstanceStatus.TERPASANG -> Triple("Installed", MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.onPrimaryContainer)
        InstanceStatus.MENGUNDUH -> Triple("Mengunduh", MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer)
        InstanceStatus.BELUM_DIUNDUH -> Triple("Belum diunduh", MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.colorScheme.onSurfaceVariant)
        InstanceStatus.RUSAK -> Triple("Rusak", MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.onErrorContainer)
        InstanceStatus.PERLU_PERBAIKAN -> Triple("Perlu perbaikan", MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.onErrorContainer)
    }
    Surface(shape = RoundedCornerShape(8.dp), color = container) {
        Text(label, Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = content)
    }
}

@Composable
private fun ManageSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(10.dp)) {
            Text(title, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface)
            Spacer(Modifier.height(6.dp))
            content()
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ManageInstanceCard(
    instance: Instance,
    repo: InstanceRepository,
    onPlay: () -> Unit,
    onChanged: () -> Unit,
    onDeleted: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    var showManage by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var messageError by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }

    // Ringkasan penyimpanan (dihitung ulang setelah aksi data/repair).
    var dataTick by remember { mutableStateOf(0) }
    var dataSize by remember(instance.id) { mutableStateOf<Long?>(null) }
    var folderCounts by remember(instance.id) { mutableStateOf<List<Pair<String, Int>>>(emptyList()) }

    var ramDraft by remember(instance.id) { mutableStateOf(instance.allocatedRamMb.toString()) }
    var javaDraft by remember(instance.id) { mutableStateOf(instance.javaRuntime) }
    var wDraft by remember(instance.id) { mutableStateOf(instance.resolutionWidth.toString()) }
    var hDraft by remember(instance.id) { mutableStateOf(instance.resolutionHeight.toString()) }
    var extraArgs by remember(instance.id) { mutableStateOf(instance.extraJvmArgs) }

    LaunchedEffect(instance.id, dataTick) {
        dataSize = runCatching { repo.instanceSizeBytes(instance.id) }.getOrNull()
        folderCounts = withContext(Dispatchers.IO) {
            val root = repo.instanceDir(instance.id)
            fun count(rel: String) = runCatching { File(root, rel).listFiles()?.size ?: 0 }.getOrDefault(0)
            listOf(
                "Mods" to count("game/mods"),
                "Saves" to count("game/saves"),
                "Resourcepacks" to count("game/resourcepacks"),
                "Shaderpacks" to count("game/shaderpacks"),
                "Config" to count("game/config"),
                "Modpacks" to count("game/modpacks"),
            )
        }
    }

    fun run(block: suspend () -> String) {
        busy = true
        message = null
        scope.launch {
            runCatching { block() }
                .onSuccess { message = it; messageError = false; onChanged(); dataTick++ }
                .onFailure { message = "Gagal: " + (it.message ?: "kesalahan tidak diketahui"); messageError = true }
            busy = false
        }
    }

    // Status dialog hapus dihitung saat dialog dibuka.
    var deleteOthers by remember { mutableStateOf<List<String>?>(null) }
    var includeShared by remember { mutableStateOf(false) }
    var sharedSize by remember { mutableStateOf(0L) }
    var includeGlobalFiles by remember { mutableStateOf(false) }
    var doBackup by remember { mutableStateOf(false) }
    LaunchedEffect(showDeleteConfirm, instance.id) {
        if (showDeleteConfirm) {
            deleteOthers = null
            doBackup = false
            val others = runCatching { repo.otherInstancesUsing(instance.minecraftVersion, instance.id) }
                .getOrDefault(emptyList())
            val all = runCatching { repo.list() }.getOrDefault(emptyList())
            val noneLeft = all.none { it.id != instance.id }
            includeGlobalFiles = noneLeft && others.isEmpty()
            deleteOthers = others.map { it.name }
            if (others.isEmpty()) {
                includeShared = true
                sharedSize = runCatching {
                    repo.sharedMinecraftSizeBytes(instance.minecraftVersion, noneLeft)
                }.getOrDefault(0L)
            } else {
                includeShared = false
                sharedSize = 0L
            }
        }
    }

    Card(modifier = modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.97f)),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.3f))) {
        Column(Modifier.padding(12.dp)) {
            // ── Kepala kartu: nama + status ──
            Row(verticalAlignment = Alignment.Top) {
                Column(Modifier.weight(1f)) {
                    Text(instance.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text("Minecraft " + instance.minecraftVersion + " · " + instance.loaderLabel(),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Spacer(Modifier.width(6.dp))
                StatusPill(instance.status)
            }
            Spacer(Modifier.height(6.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                InfoPill("RAM " + instance.allocatedRamMb + " MB")
                InfoPill("Mod " + instance.modCount)
                InfoPill("Data " + (dataSize?.let { formatBytes(it) } ?: "…"))
            }
            if (instance.status == InstanceStatus.RUSAK || instance.status == InstanceStatus.PERLU_PERBAIKAN) {
                instance.lastError?.takeIf { it.isNotBlank() }?.let {
                    Spacer(Modifier.height(4.dp))
                    Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error,
                        maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onPlay, modifier = Modifier.weight(1f), enabled = !busy) { Text("▶ PLAY", fontWeight = FontWeight.Bold) }
                OutlinedButton(onClick = { showManage = !showManage }, modifier = Modifier.weight(1f)) {
                    Text(if (showManage) "Tutup Manage" else "⚙ Manage")
                }
            }

            message?.let {
                Spacer(Modifier.height(6.dp))
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = if (messageError) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(it, Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (messageError) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSecondaryContainer)
                }
            }

            if (showManage) {
                Spacer(Modifier.height(10.dp))

                // ── 1) Konfigurasi peluncuran ──
                ManageSection("Konfigurasi Peluncuran") {
                    OutlinedTextField(ramDraft, { ramDraft = it.filter(Char::isDigit).take(5) },
                        Modifier.fillMaxWidth(), label = { Text("RAM (MB)") }, singleLine = true)
                    Spacer(Modifier.height(6.dp))
                    OutlinedTextField(javaDraft, { javaDraft = it },
                        Modifier.fillMaxWidth(), label = { Text("Java Runtime") }, singleLine = true)
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(wDraft, { wDraft = it.filter(Char::isDigit).take(4) },
                            Modifier.weight(1f), label = { Text("Lebar") }, singleLine = true)
                        OutlinedTextField(hDraft, { hDraft = it.filter(Char::isDigit).take(4) },
                            Modifier.weight(1f), label = { Text("Tinggi") }, singleLine = true)
                    }
                    Spacer(Modifier.height(6.dp))
                    OutlinedTextField(extraArgs, { extraArgs = it }, Modifier.fillMaxWidth(),
                        label = { Text("Argumen JVM tambahan (pisah spasi)") }, singleLine = true)
                    Spacer(Modifier.height(8.dp))
                    Button(onClick = {
                        run {
                            val mb = ramDraft.toIntOrNull() ?: instance.allocatedRamMb
                            repo.updateInstance(instance.id) {
                                it.copy(allocatedRamMb = mb, javaRuntime = javaDraft,
                                    resolutionWidth = (wDraft.toIntOrNull() ?: 1280).coerceIn(320, 3840),
                                    resolutionHeight = (hDraft.toIntOrNull() ?: 720).coerceIn(240, 2160),
                                    extraJvmArgs = extraArgs)
                            }
                            "Konfigurasi tersimpan."
                        }
                    }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("Simpan Konfigurasi") }
                }

                Spacer(Modifier.height(8.dp))

                // ── 2) Data & arsip ──
                ManageSection("Data & Arsip") {
                    if (folderCounts.isNotEmpty()) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            folderCounts.forEach { (label, count) ->
                                InfoPill(label + " " + count)
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                    }
                    Text("Folder instance terisolasi (game/mods, game/saves, game/config, dll.) — tidak tercampur dengan instance lain. Runtime JRE & library Mojang dipakai bersama.",
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedButton(onClick = { run { val c = repo.duplicate(instance.id); "Diduplikasi: " + (c?.name ?: "-") } },
                            enabled = !busy, modifier = Modifier.weight(1f)) { Text("Duplicate", maxLines = 1) }
                        OutlinedButton(onClick = { run { val b = repo.backupInstance(instance.id); "Backup dibuat: " + (b?.name ?: "(gagal)") } },
                            enabled = !busy, modifier = Modifier.weight(1f)) { Text("Backup", maxLines = 1) }
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedButton(onClick = {
                            run {
                                val destDir = File(repo.instanceDir(instance.id), "exports").apply { mkdirs() }
                                val f = File(destDir, instance.name.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".zip")
                                repo.exportInstance(instance.id, f)
                                "Export: " + f.absolutePath
                            }
                        }, enabled = !busy, modifier = Modifier.weight(1f)) { Text("Export .zip", maxLines = 1) }
                        OutlinedButton(onClick = {
                            run {
                                val report = repo.inspect(instance.id)
                                if (report.problems.isEmpty()) "Sehat. " + report.fixed.joinToString("; ")
                                else "Masalah: " + report.problems.joinToString("; ") +
                                    (if (report.fixed.isNotEmpty()) " | Diperbaiki: " + report.fixed.joinToString("; ") else "")
                            }
                        }, enabled = !busy, modifier = Modifier.weight(1f)) { Text("Repair", maxLines = 1) }
                    }
                }

                Spacer(Modifier.height(8.dp))

                // ── 3) Zona berbahaya ──
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.35f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(10.dp)) {
                        Text("Hapus Instance", style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.error)
                        Spacer(Modifier.height(3.dp))
                        Text("Menghapus permanen folder instance ini dari perangkat: mods, saves, config, resourcepacks, shaderpacks, screenshots, modpacks, loaderlibs, backups, exports, dan metadata. Tidak bisa dibatalkan.",
                            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.height(8.dp))
                        OutlinedButton(onClick = { showDeleteConfirm = true }, enabled = !busy,
                            modifier = Modifier.fillMaxWidth(),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error)) {
                            Text("Hapus Instance", color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }
    }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { if (!busy) showDeleteConfirm = false },
            title = { Text("Hapus instance ini?") },
            text = {
                Column {
                    Text(instance.name, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(4.dp))
                    Text("Semua file instance akan dihapus permanen dari perangkat: " +
                        "mods, saves/world, config, resourcepacks, shaderpacks, screenshots, modpacks, " +
                        "loaderlibs, backups, exports, dan metadata instance." +
                        (dataSize?.let { " Ukuran saat ini ± " + formatBytes(it) + "." } ?: ""),
                        style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = doBackup, onCheckedChange = { doBackup = it }, enabled = !busy)
                        Text("Backup dulu (.zip di instances/_backups)", style = MaterialTheme.typography.bodySmall)
                    }
                    val others = deleteOthers
                    when {
                        others == null -> {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                                Spacer(Modifier.width(6.dp))
                                Text("Memeriksa file Minecraft bersama…", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                        others.isNotEmpty() -> {
                            Text("File Minecraft bersama untuk versi " + instance.minecraftVersion +
                                " (client.jar, assets, libraries) tetap disimpan karena masih dipakai instance lain: " +
                                others.joinToString(", ") + ".",
                                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        else -> {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked = includeShared, onCheckedChange = { includeShared = it }, enabled = !busy)
                                Text("Hapus juga file Minecraft versi " + instance.minecraftVersion +
                                    (if (includeGlobalFiles) " + assets/libraries (tidak ada instance lain)" else "") +
                                    (if (sharedSize > 0) " (± " + formatBytes(sharedSize) + ")" else ""),
                                    style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = !busy && deleteOthers != null, onClick = {
                    busy = true
                    scope.launch {
                        runCatching {
                            var backupPath: String? = null
                            if (doBackup) {
                                val zip = repo.backupInstance(instance.id)
                                if (zip != null) {
                                    val outDir = File(repo.instanceDir(instance.id).parentFile, "_backups").apply { mkdirs() }
                                    val safeName = instance.name.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "instance" }
                                    val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(java.util.Date())
                                    val dest = File(outDir, safeName + "-" + stamp + ".zip")
                                    zip.copyTo(dest, overwrite = true)
                                    backupPath = dest.absolutePath
                                }
                            }
                            repo.delete(instance.id)
                            if (includeShared && deleteOthers?.isEmpty() == true) {
                                repo.deleteSharedMinecraft(instance.minecraftVersion, includeGlobalFiles)
                            }
                            backupPath
                        }.onSuccess {
                            showDeleteConfirm = false
                            busy = false
                            onDeleted()
                            onChanged()
                        }.onFailure { e ->
                            busy = false
                            showDeleteConfirm = false
                            message = "Gagal menghapus: " + (e.message ?: "kesalahan tidak diketahui")
                            messageError = true
                            onChanged()
                        }
                    }
                }) { Text("Hapus Permanen", color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.Bold) }
            },
            dismissButton = { TextButton(onClick = { showDeleteConfirm = false }, enabled = !busy) { Text("Batal") } },
        )
    }
}
