package com.axel.launcher.feature.account

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Manajer akun Minecraft ala PrismLauncher/Pojav:
 * - Daftar semua akun tersimpan (Microsoft, Ely.by, offline); pilih salah satu
 *   sebagai akun aktif untuk peluncuran, refresh profil/skin, atau hapus.
 * - Tambah akun Microsoft (device code: kode + buka browser, polling otomatis).
 * - Tambah akun Ely.by (username/email + password, mendukung kode 2FA).
 * - Tambah akun offline dengan nama player sendiri.
 * Password tidak pernah disimpan; token hanya di perangkat.
 */
@Composable
fun MicrosoftLoginDialog(
    accounts: List<AccountRecord>,
    activeAccountId: String?,
    playerName: String,
    onDismiss: () -> Unit,
    onSelectAccount: (AccountRecord) -> Unit,
    onRemoveAccount: (AccountRecord) -> Unit,
    onAccountRefreshed: (AccountRecord) -> Unit,
    onMicrosoftAccount: (MicrosoftAccount) -> Unit,
    onElyAccount: (ElyAccount) -> Unit,
    onOfflineName: (String) -> Unit,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()

    var device by remember { mutableStateOf<DeviceCodeInfo?>(null) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var msAdded by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var copied by remember { mutableStateOf(false) }
    var draft by remember(playerName) { mutableStateOf(playerName) }
    var offlineStatus by remember { mutableStateOf<String?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }

    // Refresh profil/skin akun yang sedang diproses.
    var refreshingId by remember { mutableStateOf<String?>(null) }
    var refreshStatus by remember { mutableStateOf<String?>(null) }
    var refreshError by remember { mutableStateOf<String?>(null) }

    // State form Ely.by (password tidak pernah disimpan di luar dialog).
    var elyUser by remember { mutableStateOf("") }
    var elyPass by remember { mutableStateOf("") }
    var elyTotp by remember { mutableStateOf("") }
    var elyBusy by remember { mutableStateOf(false) }
    var elyNeeds2fa by remember { mutableStateOf(false) }
    var elyError by remember { mutableStateOf<String?>(null) }
    var elyStatus by remember { mutableStateOf<String?>(null) }

    fun cancelAll() {
        job?.cancel()
        job = null
        busy = false
        device = null
        status = null
        elyBusy = false
        elyStatus = null
    }

    DisposableEffect(Unit) { onDispose { job?.cancel() } }

    fun startMicrosoftLogin() {
        cancelAll()
        error = null
        msAdded = null
        copied = false
        busy = true
        status = "Requesting a login code from Microsoft…"
        job = scope.launch {
            try {
                val info = MicrosoftAuth.requestDeviceCode()
                device = info
                status = "Open the Microsoft page and enter the code below."
                val account = MicrosoftAuth.pollAndSignIn(info)
                device = null
                busy = false
                status = null
                msAdded = "Signed in as " + account.username + ". Added to accounts and set as active."
                onMicrosoftAccount(account)
            } catch (e: CancellationException) {
                throw e
            } catch (e: MicrosoftAuthException) {
                error = e.message ?: "Microsoft login failed."
                status = null
                device = null
                busy = false
            } catch (e: Exception) {
                error = "Microsoft login failed: " + (e.message ?: "unknown error")
                status = null
                device = null
                busy = false
            }
        }
    }

    fun startElyLogin() {
        cancelAll()
        elyError = null
        elyStatus = null
        if (elyUser.isBlank() || elyPass.isEmpty()) {
            elyError = "Enter your Ely.by username/email and password."
            return
        }
        if (elyNeeds2fa && elyTotp.isBlank()) {
            elyError = "Enter the 6-digit two-factor code from your authenticator app."
            return
        }
        elyBusy = true
        elyStatus = "Signing in to Ely.by…"
        job = scope.launch {
            try {
                val account = ElyByAuth.authenticate(
                    login = elyUser.trim(),
                    password = elyPass,
                    totp = if (elyNeeds2fa) elyTotp.trim() else null,
                )
                elyPass = ""
                elyTotp = ""
                elyBusy = false
                elyStatus = "Signed in as " + account.username + ". Added to accounts and set as active."
                onElyAccount(account)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ElyTwoFactorRequiredException) {
                elyNeeds2fa = true
                elyError = e.message ?: "Two-factor code required."
                elyStatus = null
                elyBusy = false
            } catch (e: ElyByAuthException) {
                elyError = e.message ?: "Ely.by login failed."
                elyStatus = null
                elyBusy = false
            } catch (e: Exception) {
                elyError = "Ely.by login failed: " + (e.message ?: "unknown error")
                elyStatus = null
                elyBusy = false
            }
        }
    }

    fun refreshAccount(record: AccountRecord) {
        if (refreshingId != null) return
        refreshingId = record.id
        refreshStatus = null
        refreshError = null
        scope.launch {
            try {
                val updated = AccountManager.refreshAccount(context.applicationContext, record)
                onAccountRefreshed(updated)
                refreshStatus = "Refreshed " + updated.username + " — profile and skin updated."
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                refreshError = "Could not refresh " + record.username + ": " +
                    (e.message ?: "unknown error")
            } finally {
                refreshingId = null
            }
        }
    }

    AlertDialog(
        onDismissRequest = { cancelAll(); onDismiss() },
        title = { Text("Accounts") },
        text = {
            // Tinggi DIBATASI: isi teks AlertDialog diukur dengan batas tak
            // hingga — verticalScroll langsung di sini melempar
            // IllegalStateException (infinity constraints) = FC saat dibuka.
            Box(Modifier.heightIn(max = 360.dp)) {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                // ── Daftar akun tersimpan ──
                if (accounts.isEmpty()) {
                    Text(
                        "No accounts saved yet. Add a Microsoft, Ely.by, or offline account below.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Text(
                        "Active account is used when launching Minecraft.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(6.dp))
                    accounts.forEach { account ->
                        val active = account.id == activeAccountId
                        Card(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = if (active) MaterialTheme.colorScheme.primaryContainer
                                else MaterialTheme.colorScheme.surface
                            ),
                        ) {
                            Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            account.username,
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.Bold,
                                        )
                                        Text(
                                            account.typeLabel + if (active) " · Active" else "",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    if (!active) {
                                        TextButton(
                                            onClick = { onSelectAccount(account) },
                                            enabled = refreshingId == null,
                                        ) { Text("Use") }
                                    }
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    TextButton(
                                        onClick = { refreshAccount(account) },
                                        enabled = refreshingId == null,
                                    ) {
                                        Text(if (refreshingId == account.id) "Refreshing…" else "Refresh skin")
                                    }
                                    TextButton(
                                        onClick = { onRemoveAccount(account) },
                                        enabled = refreshingId == null,
                                    ) { Text("Remove") }
                                }
                            }
                        }
                    }
                }
                refreshStatus?.let {
                    Spacer(Modifier.height(4.dp))
                    Text(it, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary)
                }
                refreshError?.let {
                    Spacer(Modifier.height(4.dp))
                    Text(it, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error)
                }

                // ── Tambah akun Microsoft ──
                Spacer(Modifier.height(14.dp))
                Text("Add Microsoft account", style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold)
                Text(
                    "Sign in with a Microsoft account that owns Minecraft: Java Edition.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                val code = device
                if (!busy) {
                    Button(onClick = { startMicrosoftLogin() }, modifier = Modifier.fillMaxWidth()) {
                        Text("Login with Microsoft")
                    }
                } else if (code != null) {
                    Text("1. Open the following page and enter the code:",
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
                        }) { Text(if (copied) "Copied" else "Copy code") }
                        OutlinedButton(onClick = {
                            val target = code.verificationUriComplete ?: code.verificationUri
                            val opened = runCatching {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(target)))
                            }.isSuccess
                            if (!opened) error = "No browser found. Open " + target + " manually."
                        }) { Text("Open browser") }
                    }
                }
                if (busy) {
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(16.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(status ?: "Waiting for login…", style = MaterialTheme.typography.bodySmall)
                    }
                    Spacer(Modifier.height(6.dp))
                    TextButton(onClick = { cancelAll() }) { Text("Cancel login") }
                }
                msAdded?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(it, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary)
                }
                error?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(it, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error)
                }

                // ── Tambah akun Ely.by ──
                Spacer(Modifier.height(14.dp))
                Text("Add Ely.by account", style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold)
                Text(
                    "Third-party account service (ely.by). Uses the official authserver.ely.by; " +
                        "authlib-injector is added automatically when launching the game.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = elyUser, onValueChange = { elyUser = it },
                    label = { Text("Ely.by username or email") }, singleLine = true,
                    enabled = !elyBusy,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = elyPass, onValueChange = { elyPass = it },
                    label = { Text("Ely.by password") }, singleLine = true,
                    enabled = !elyBusy,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (elyNeeds2fa) {
                    Spacer(Modifier.height(6.dp))
                    OutlinedTextField(
                        value = elyTotp, onValueChange = { elyTotp = it.filter(Char::isDigit).take(8) },
                        label = { Text("Two-factor code (authenticator app)") }, singleLine = true,
                        enabled = !elyBusy,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Spacer(Modifier.height(8.dp))
                if (!elyBusy) {
                    Button(onClick = { startElyLogin() }, modifier = Modifier.fillMaxWidth()) {
                        Text("Login with Ely.by")
                    }
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(16.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(elyStatus ?: "Signing in…", style = MaterialTheme.typography.bodySmall)
                    }
                    Spacer(Modifier.height(4.dp))
                    TextButton(onClick = { cancelAll() }) { Text("Cancel login") }
                }
                if (!elyBusy) {
                    elyStatus?.let {
                        Spacer(Modifier.height(8.dp))
                        Text(it, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary)
                    }
                }
                elyError?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(it, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error)
                }

                // ── Tambah akun offline ──
                Spacer(Modifier.height(14.dp))
                Text("Add offline account", style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold)
                Text(
                    "The name is used as the player name. A deterministic offline UUID is generated like PrismLauncher/Pojav.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = draft, onValueChange = { draft = it.take(16) },
                    label = { Text("Offline player name") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(6.dp))
                OutlinedButton(
                    onClick = {
                        cancelAll()
                        val name = draft.trim().ifBlank { "Steve" }
                        onOfflineName(name)
                        offlineStatus = "Offline account " + name + " added and set as active."
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Add offline account") }
                offlineStatus?.let {
                    Spacer(Modifier.height(6.dp))
                    Text(it, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary)
                }
            }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = { cancelAll(); onDismiss() }) { Text("Close") }
        },
    )
}
