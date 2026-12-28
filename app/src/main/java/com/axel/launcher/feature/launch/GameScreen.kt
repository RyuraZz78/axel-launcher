package com.axel.launcher.feature.launch

import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.axel.launcher.feature.launch.nativebridge.NativeBridge
import com.axel.launcher.feature.touchcontrol.OverlayFeature
import com.axel.launcher.feature.touchcontrol.OverlayTheme
import com.axel.launcher.feature.touchcontrol.TouchOverlay
import kotlinx.coroutines.delay

/**
 * Layar game: SurfaceView tempat bridge native menggambar, di atasnya
 * TouchOverlay interaktif (theme/fitur dari tab Kontrol).
 *
 * Alur jujurnya:
 *  - Surface dibuat -> NativeBridge.startGame(surface,...) dipanggil.
 *  - Bila lib/native belum ada, startGame mengembalikan pesan BELUM_TERSEDIA
 *    atau melempar — pesan itu DITAMPILKAN apa adanya di atas surface.
 *    Tidak ada layar hitam yang berpura-pura menjadi game.
 *  - Drag di layar (area kamera) diteruskan ke bridge sebagai TOUCH_MOVE
 *    (kursor mouse GLFW) + tombol kiri ditekan saat mulai drag.
 *  - Tombol overlay meneruskan KEY_DOWN/KEY_UP (keycode GLFW) ke bridge.
 * Surface hanya hidup selama composable ini di komposisi; tidak disimpan.
 */
@Composable
fun GameScreen(
    args: List<String>,
    env: Map<String, String>,
    theme: OverlayTheme,
    visibleFeatures: Set<OverlayFeature>,
    onExit: () -> Unit,
    modifier: Modifier = Modifier,
    warnings: List<String> = emptyList(),
) {
    // Dialog layar penuh: menutupi seluruh layar (termasuk rail & bilah judul
    // launcher) dan menyembunyikan status/nav bar saat bermain.
    Dialog(
        onDismissRequest = { /* tidak ditutup lewat Back; keluar lewat tombol Keluar */ },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
            dismissOnBackPress = true, // Back ditelan agar tidak menutup activity saat bermain
            dismissOnClickOutside = false,
        ),
    ) {
        val view = LocalView.current
        DisposableEffect(Unit) {
            val window = (view.parent as? DialogWindowProvider)?.window
            if (window != null) {
                window.setBackgroundDrawable(ColorDrawable(android.graphics.Color.BLACK))
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_FULLSCREEN)
                WindowCompat.setDecorFitsSystemWindows(window, false)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    val attrs = window.attributes
                    attrs.layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                    window.attributes = attrs
                }
                val controller = WindowCompat.getInsetsController(window, window.decorView)
                controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(WindowInsetsCompat.Type.systemBars())
            }
            onDispose { /* jendela dialog ditutup; status bar activity kembali normal */ }
        }
        GameScreenBody(
            args = args,
            env = env,
            theme = theme,
            visibleFeatures = visibleFeatures,
            onExit = onExit,
            modifier = modifier,
            warnings = warnings,
        )
    }
}

@Composable
private fun GameScreenBody(
    args: List<String>,
    env: Map<String, String>,
    theme: OverlayTheme,
    visibleFeatures: Set<OverlayFeature>,
    onExit: () -> Unit,
    modifier: Modifier = Modifier,
    warnings: List<String> = emptyList(),
) {
    val context = LocalContext.current
    var statusText by remember { mutableStateOf("Memulai bridge native…") }
    var surfaceRef by remember { mutableStateOf<android.view.Surface?>(null) }
    var started by remember { mutableStateOf(false) }

    DisposableEffect(surfaceRef) {
        val surf = surfaceRef
        if (surf != null && surf.isValid && !started) {
            started = true
            val result = runCatching { NativeBridge.startGame(surf, args, env) }
            statusText = result.getOrElse { "GAGAL: ${it.message ?: "bridge tidak bisa dipanggil"}" }
        }
        onDispose { /* Surface dilepas oleh SurfaceView holders; tidak disimpan */ }
    }

    // Pantau status bridge tiap 500 ms: MEMUAT_JVM → MEMBUAT_JVM → MENJALANKAN →
    // SELESAI / GAGAL. Dihentikan otomatis saat composable ini keluar dari komposisi.
    LaunchedEffect(started) {
        if (!started) return@LaunchedEffect
        while (true) {
            val s = NativeBridge.status()
            if (s.isNotBlank() && s != "Siap.") statusText = s
            delay(500)
        }
    }

    val failed = statusText.startsWith("BELUM_TERSEDIA") || statusText.startsWith("GAGAL") ||
        statusText.startsWith("Gagal")
    val finished = statusText.startsWith("SELESAI")

    Box(modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            factory = { ctx ->
                SurfaceView(ctx).apply {
                    holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(holder: SurfaceHolder) {
                            surfaceRef = holder.surface
                        }
                        override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {
                            surfaceRef = holder.surface
                        }
                        override fun surfaceDestroyed(holder: SurfaceHolder) {
                            if (surfaceRef == holder.surface) surfaceRef = null
                        }
                    })
                }
            },
            modifier = Modifier.fillMaxSize()
                // Area kamera: drag diteruskan ke game (TOUCH_MOVE)
                .pointerInput(Unit) {
                    detectDragGestures(
                        onDragStart = { off ->
                            NativeBridge.sendInput(
                                NativeBridge.InputEvent.TOUCH_DOWN,
                                off.x / size.width.coerceAtLeast(1),
                                off.y / size.height.coerceAtLeast(1), 0f,
                            )
                        },
                        onDrag = { change, _ ->
                            NativeBridge.sendInput(
                                NativeBridge.InputEvent.TOUCH_MOVE,
                                change.position.x / size.width.coerceAtLeast(1),
                                change.position.y / size.height.coerceAtLeast(1), 0f,
                            )
                        },
                        onDragEnd = {
                            NativeBridge.sendInput(NativeBridge.InputEvent.TOUCH_UP, 0f, 0f, 0f)
                        },
                        onDragCancel = {
                            NativeBridge.sendInput(NativeBridge.InputEvent.TOUCH_UP, 0f, 0f, 0f)
                        },
                    )
                },
        )

        // Arah gerak aktif dari joystick/d-pad (keycode GLFW: W A S D).
        val moveKeys = remember { mutableSetOf<Int>() }
        fun updateMoveKeys(dx: Float, dy: Float) {
            val desired = mutableSetOf<Int>()
            if (dx < -0.35f) desired += 65   // A
            if (dx > 0.35f) desired += 68    // D
            if (dy < -0.35f) desired += 87   // W
            if (dy > 0.35f) desired += 83    // S
            (moveKeys - desired).forEach { code ->
                NativeBridge.sendInput(NativeBridge.InputEvent.KEY_UP, code.toFloat(), 0f, 0f)
            }
            (desired - moveKeys).forEach { code ->
                NativeBridge.sendInput(NativeBridge.InputEvent.KEY_DOWN, code.toFloat(), 0f, 0f)
            }
            moveKeys.clear()
            moveKeys.addAll(desired)
        }

        // Overlay sentuh aktif — event diteruskan ke bridge, BUKAN hilang.
        TouchOverlay(
            theme = theme,
            visibleFeatures = visibleFeatures,
            onButton = { feature, pressed ->
                when (feature) {
                    // Gerak & hotbar ditangani lewat onJoystick/onHotbarSlot.
                    OverlayFeature.JOYSTICK, OverlayFeature.DPAD, OverlayFeature.HOTBAR,
                    OverlayFeature.CAMERA_GESTURE -> Unit
                    OverlayFeature.ATTACK -> NativeBridge.sendInput(
                        if (pressed) NativeBridge.InputEvent.MOUSE_DOWN else NativeBridge.InputEvent.MOUSE_UP,
                        0f, 0f, 0f, // tombol kiri mouse
                    )
                    OverlayFeature.INTERACT -> NativeBridge.sendInput(
                        if (pressed) NativeBridge.InputEvent.MOUSE_DOWN else NativeBridge.InputEvent.MOUSE_UP,
                        1f, 0f, 0f, // tombol kanan mouse
                    )
                    else -> {
                        // Keycode GLFW (dipakai LWJGL/Pojav).
                        val code: Int? = when (feature) {
                            OverlayFeature.JUMP -> 32        // Space
                            OverlayFeature.SNEAK -> 340      // Left Shift
                            OverlayFeature.SPRINT -> 341     // Left Control
                            OverlayFeature.FLY -> 32         // Space (lompat ganda untuk terbang)
                            OverlayFeature.INVENTORY -> 69   // E
                            OverlayFeature.CHAT -> 84        // T
                            OverlayFeature.DROP -> 81        // Q
                            OverlayFeature.PAUSE -> 256      // Esc
                            OverlayFeature.PERSPECTIVE -> 294 // F5
                            else -> null
                        }
                        if (code != null) {
                            NativeBridge.sendInput(
                                if (pressed) NativeBridge.InputEvent.KEY_DOWN else NativeBridge.InputEvent.KEY_UP,
                                code.toFloat(), 0f, 0f,
                            )
                        }
                    }
                }
            },
            onJoystick = { dx, dy -> updateMoveKeys(dx, dy) },
            onHotbarSlot = { slot ->
                // Slot 1..9 = keycode GLFW 49..57 (tekan lalu lepas).
                val code = 48 + slot.coerceIn(1, 9)
                NativeBridge.sendInput(NativeBridge.InputEvent.KEY_DOWN, code.toFloat(), 0f, 0f)
                NativeBridge.sendInput(NativeBridge.InputEvent.KEY_UP, code.toFloat(), 0f, 0f)
            },
        )

        // Status jujur bila bridge menolak/gagal (tidak pernah disamarkan)
        if (failed || finished) {
            Card(
                Modifier.align(Alignment.Center).padding(20.dp),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.98f)),
                border = BorderStroke(2.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)),
            ) {
                Column(Modifier.padding(16.dp)) {
                    Text(
                        if (finished) "Game ditutup" else "Game tidak bisa dimulai",
                        style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(statusText, style = MaterialTheme.typography.bodyMedium)
                    if (warnings.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        warnings.forEach { w ->
                            Text("• $w", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error)
                        }
                    }
                    if (!finished) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "Buka tab Instance, pilih instance, lalu tekan ▶ Mainkan.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Button(onClick = onExit) { Text("← Kembali ke Launcher") }
                }
            }
        } else {
            // Bridge sedang bekerja (MEMUAT_JVM / MEMBUAT_JVM / MENJALANKAN): status ringkas + tombol keluar
            Column(
                Modifier.align(Alignment.TopCenter).padding(8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Row(
                    Modifier
                        .background(Color.Black.copy(alpha = 0.65f), RoundedCornerShape(12.dp))
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(statusText, color = Color.White, style = MaterialTheme.typography.labelSmall)
                    Spacer(Modifier.width(8.dp))
                    TextButton(onClick = onExit) { Text("Keluar", color = Color.White) }
                }
                warnings.forEach { w ->
                    Text(
                        "⚠ $w",
                        color = Color(0xFFFFD54F),
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier
                            .padding(top = 4.dp)
                            .background(Color.Black.copy(alpha = 0.70f), RoundedCornerShape(8.dp))
                            .padding(horizontal = 8.dp, vertical = 2.dp),
                    )
                }
            }
        }
    }
}
