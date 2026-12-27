package com.axel.launcher.feature.account

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Dialog login akun Minecraft:
 * - Login dengan Microsoft (device code: tampil kode + buka browser, polling otomatis).
 * - Atau tetap main offline dengan nama player lama.
 * - Saat sudah login: tampilkan akun aktif + tombol keluar.
 */
@Composable
fun MicrosoftLoginDialog(
    msAccount: MicrosoftAccount?,
    playerName: String,
    onDismiss: () -> Unit,
    onMicrosoftAccount: (MicrosoftAccount) -> Unit,
    onOfflineName: (String) -> Unit,
    onLogoutMicrosoft: () -> Unit,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()

    var device by remember { mutableStateOf<DeviceCodeInfo?>(null) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var copied by remember { mutableStateOf(false) }
    var draft by remember(playerName) { mutableStateOf(playerName) }
    var job by remember { mutableStateOf<Job?>(null) }

    fun cancelLogin() {
        job?.cancel()
        job = null
        busy = false
        device = null
        status = null
    }

    DisposableEffect(Unit) { onDispose { job?.cancel() } }

    fun startMicrosoftLogin() {
        cancelLogin()
        error = null
        copied = false
        busy = true
        status = "Meminta kode login ke Microsoft…"
        job = scope.launch {
            try {
                val info = MicrosoftAuth.requestDeviceCode()
                device = info
                status = "Buka halaman Microsoft lalu masukkan kode di bawah."
                val account = MicrosoftAuth.pollAndSignIn(info)
                status = "Berhasil masuk sebagai " + account.username + "."
                device = null
                busy = false
                onMicrosoftAccount(account)
            } catch (e: CancellationException) {
                throw e
            } catch (e: MicrosoftAuthException) {
                error = e.message ?: "Login Microsoft gagal."
                status = null
                device = null
                busy = false
            } catch (e: Exception) {
                error = "Login Microsoft gagal: " + (e.message ?: "kesalahan tidak diketahui")
                status = null
                device = null
                busy = false
            }
        }
    }

    AlertDialog(
        onDismissRequest = { cancelLogin(); onDismiss() },
        title = { Text("Akun Minecraft") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (msAccount != null) {
                    Text("Login sebagai", style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(msAccount.username, style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold)
                    Text("Akun Microsoft · online", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(10.dp))
                    OutlinedButton(onClick = { cancelLogin(); onLogoutMicrosoft() }) {
                        Text("Keluar dari Microsoft")
                    }
                    Spacer(Modifier.height(12.dp))
                } else {
                    Text(
                        "Masuk dengan akun Microsoft yang memiliki Minecraft: Java Edition.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    val code = device
                    if (!busy) {
                        Button(onClick = { startMicrosoftLogin() }, modifier = Modifier.fillMaxWidth()) {
                            Text("Login dengan Microsoft")
                        }
                    } else if (code != null) {
                        Text("1. Buka halaman berikut dan masukkan kode:",
                            style = MaterialTheme.typography.bodySmall)
                        Spacer(Modifier.height(4.dp))
                        Text(
                            code.userCode,
                            style = MaterialTheme.typography.headlineSmall,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(code.verificationUri, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = {
                                clipboard.setText(AnnotatedString(code.userCode))
                                copied = true
                            }) { Text(if (copied) "Tersalin" else "Salin kode") }
                            OutlinedButton(onClick = {
                                val opened = runCatching {
                                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(code.verificationUri)))
                                }.isSuccess
                                if (!opened) error = "Tidak ada browser. Buka " + code.verificationUri + " secara manual."
                            }) { Text("Buka browser") }
                        }
                    }
                    if (busy) {
                        Spacer(Modifier.height(8.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(Modifier.size(16.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(status ?: "Menunggu login…", style = MaterialTheme.typography.bodySmall)
                        }
                        Spacer(Modifier.height(6.dp))
                        TextButton(onClick = { cancelLogin() }) { Text("Batalkan login") }
                    }
                }

                error?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(it, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error)
                }

                if (msAccount == null) {
                    Spacer(Modifier.height(14.dp))
                    Text("Atau main offline", style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold)
                    Text("Nama dipakai sebagai nama player & avatar.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(6.dp))
                    OutlinedTextField(
                        value = draft, onValueChange = { draft = it.take(16) },
                        label = { Text("Nama player offline") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(6.dp))
                    OutlinedButton(
                        onClick = {
                            cancelLogin()
                            onOfflineName(draft.ifBlank { "Steve" })
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Pakai akun offline") }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = { cancelLogin(); onDismiss() }) { Text("Tutup") }
        },
    )
}