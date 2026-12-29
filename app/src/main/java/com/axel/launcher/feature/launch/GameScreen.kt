package com.axel.launcher.feature.launch

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.Window
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.axel.launcher.feature.launch.nativebridge.NativeBridge
import com.axel.launcher.feature.music.MusicPlayerController
import com.axel.launcher.feature.touchcontrol.ControlPrefs
import com.axel.launcher.feature.touchcontrol.CustomButton
import com.axel.launcher.feature.touchcontrol.OverlayFeature
import com.axel.launcher.feature.touchcontrol.OverlayTheme
import com.axel.launcher.feature.touchcontrol.TouchOverlay
import com.axel.launcher.feature.ui.IconLabel
import com.axel.launcher.feature.ui.MinimalIcon
import com.axel.launcher.feature.ui.MinimalIconKind
import org.lwjgl.glfw.CallbackBridge
import kotlinx.coroutines.delay
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Layar game: SurfaceView tempat bridge native menggambar, di atasnya
 * TouchOverlay interaktif (theme/fitur dari tab Kontrol).
 *
 * Alur jujurnya:
 *  - Surface dibuat -> NativeBridge.startGame(surface,...) dipanggil.
 *  - Bila lib/native belum ada, startGame mengembalikan pesan BELUM_TERSEDIA
 *    atau melempar — pesan itu DITAMPILKAN apa adanya di atas surface.
 *    Tidak ada layar hitam yang berpura-pura menjadi game.
 *  - Deteksi menu vs in-game memakai status grab kursor GLFW dari
 *    CallbackBridge.onGrabStateChanged (ringan, tanpa membaca memori game):
 *    kursor bebas = menu/GUI, kursor di-grab = in-game.
 *  - Di menu: sentuhan langsung menjadi kursor + klik kiri di titik sentuh
 *    (geser = drag kursor dengan tombol kiri tertahan) sehingga semua tombol
 *    dan slider Minecraft terjangkau.
 *  - Di in-game: geser jari hanya memutar kamera dengan delta relatif gaya
 *    Pojav (TOUCH_MOVE); klik kiri/kanan memakai tombol overlay Attack/Interact.
 *  - Setelah masuk dunia, saat inventory/GUI terbuka hanya tombol Inventory &
 *    Pause yang tetap tampil agar pemain selalu bisa menutup inventory.
 *  - Status bar & navigation bar disembunyikan otomatis (immersive sticky)
 *    dan disembunyikan ulang bila muncul lagi.
 *  - Tombol overlay meneruskan KEY_DOWN/KEY_UP (keycode GLFW) ke bridge.
 *  - Tombol Keyboard default membuka keyboard virtual Android (EditText
 *    tersembunyi); ketikan/Backspace/Enter diteruskan ke game dan tombolnya
 *    tetap tampil saat di menu agar kolom teks menu bisa diisi.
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
    musicController: MusicPlayerController? = null,
    customButtons: List<CustomButton> = emptyList(),
) {
    // Dirender langsung di window Activity (root launcher tidak dikomposisi
    // saat bermain). Tanpa Dialog terpisah: SurfaceView mengisi seluruh layar
    // termasuk area cutout sehingga tidak ada celah hitam di tepi layar.
    val context = LocalContext.current
    DisposableEffect(Unit) {
        val window = findActivity(context)?.window
        var prevCutout = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
        var prevSoftInput = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_UNSPECIFIED
        if (window != null) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            WindowCompat.setDecorFitsSystemWindows(window, false)
            prevSoftInput = window.attributes.softInputMode
            // Keyboard pencarian musik tidak boleh mengubah ukuran permukaan game.
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val attrs = window.attributes
                prevCutout = attrs.layoutInDisplayCutoutMode
                attrs.layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                } else {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
                window.attributes = attrs
            }
            hideSystemBars(window)
            window.decorView.post { hideSystemBars(window) }
            ViewCompat.setOnApplyWindowInsetsListener(window.decorView) { _, insets ->
                if (insets.isVisible(WindowInsetsCompat.Type.systemBars())) {
                    window.decorView.post { hideSystemBars(window) }
                }
                insets
            }
        }
        onDispose {
            if (window != null) {
                runCatching {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    window.setSoftInputMode(prevSoftInput)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        val attrs = window.attributes
                        attrs.layoutInDisplayCutoutMode = prevCutout
                        window.attributes = attrs
                    }
                    WindowCompat.setDecorFitsSystemWindows(window, true)
                    ViewCompat.setOnApplyWindowInsetsListener(window.decorView, null)
                    hideSystemBars(window)
                }
            }
        }
    }
    GameScreenBody(
        args = args,
        env = env,
        theme = theme,
        visibleFeatures = visibleFeatures,
        onExit = onExit,
        modifier = modifier,
        warnings = warnings,
        musicController = musicController,
        customButtons = customButtons,
    )
}

/** Sembunyikan status bar & navigation bar dengan perilaku immersive sticky. */
private fun hideSystemBars(window: Window) {
    val controller = WindowCompat.getInsetsController(window, window.decorView)
    controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    controller.hide(WindowInsetsCompat.Type.systemBars())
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
    musicController: MusicPlayerController? = null,
    customButtons: List<CustomButton> = emptyList(),
) {
    val context = LocalContext.current
    var statusText by remember { mutableStateOf("Starting native bridge…") }
    var surfaceRef by remember { mutableStateOf<android.view.Surface?>(null) }
    var started by remember { mutableStateOf(false) }
    var showExitConfirm by remember { mutableStateOf(false) }
    // Status grab kursor untuk UI Compose (zona hotbar hanya aktif in-game).
    var inGame by remember { mutableStateOf(CallbackBridge.isCursorGrabbed()) }
    // True setelah pemain pernah masuk ke dunia: saat inventory/GUI terbuka,
    // tombol Inventory & Pause tetap ditampilkan agar inventory bisa ditutup.
    var enteredWorld by remember { mutableStateOf(false) }
    // Keyboard virtual (tombol KEYBOARD): status aktif untuk sorotan tombol.
    var keyboardActive by remember { mutableStateOf(false) }
    // Referensi EditText tersembunyi disimpan di holder non-state agar factory
    // AndroidView tidak menulis state Compose saat komposisi.
    val textInputHolder = remember { TextInputHolder() }
    DisposableEffect(Unit) {
        onDispose { runCatching { textInputHolder.view?.disableInput() } }
    }
    val winW = env["AXEL_WINDOW_WIDTH"]?.toIntOrNull()?.coerceIn(2, 8192) ?: 1280
    val winH = env["AXEL_WINDOW_HEIGHT"]?.toIntOrNull()?.coerceIn(2, 8192) ?: 720
    // Hotbar Minecraft asli: 182 x 22 GUI px dikali GUI scale (options.txt
    // guiScale, 0 = auto) dibagi ukuran jendela game.
    val guiScale = remember(winW, winH, env["AXEL_GAME_DIR"]) {
        readGuiScale(env["AXEL_GAME_DIR"], winW, winH)
    }
    val hotbarWidthFraction = (182f * guiScale / winW.toFloat()).coerceIn(0.05f, 1f)
    val hotbarHeightFraction = (22f * guiScale / winH.toFloat()).coerceIn(0.02f, 1f)

    // Kursor GLFW bersama untuk semua sumber gerak kamera (area layar kosong
    // maupun jari yang sedang menahan tombol kontrol) agar tidak saling lompat.
    var screenHeightPx by remember { mutableFloatStateOf(0f) }
    var cursorX by remember { mutableFloatStateOf(0f) }
    var cursorY by remember { mutableFloatStateOf(0f) }
    val rotateCamera: (Float, Float) -> Unit = { dx, dy ->
        if (dx != 0f || dy != 0f) {
            val sensitivity = 1.4f * (1080f / screenHeightPx.coerceAtLeast(1f))
            cursorX += dx * sensitivity
            cursorY += dy * sensitivity
            NativeBridge.sendInput(
                NativeBridge.InputEvent.TOUCH_MOVE,
                cursorX / winW.toFloat(),
                cursorY / winH.toFloat(),
                0f,
            )
        }
    }

    // Surface yang sudah tersambung ke bridge native (holder non-state).
    val nativeSurface = remember { NativeSurfaceHolder() }
    DisposableEffect(surfaceRef) {
        val surf = surfaceRef
        if (surf == null || !surf.isValid) {
            nativeSurface.attached = null
        } else if (nativeSurface.attached !== surf) {
            if (!started) {
                val bridgeStatus = NativeBridge.status()
                val sessionAlive = NativeBridge.isJvmUsed() ||
                    RUNNING_STATUS_PREFIXES.any { bridgeStatus.startsWith(it) }
                if (sessionAlive) {
                    // Activity dibuat ulang saat JVM sudah berjalan di proses ini:
                    // jangan panggil startGame lagi (satu JVM per proses), cukup
                    // sambungkan ulang permukaan lalu lanjutkan sesi.
                    started = true
                    nativeSurface.attached = surf
                    NativeBridge.updateSurface(surf)
                } else {
                    started = true
                    nativeSurface.attached = surf
                    val result = runCatching { NativeBridge.startGame(surf, args, env) }
                    statusText = result.getOrElse { "FAILED: ${it.message ?: "bridge could not be called"}" }
                }
            } else {
                // Surface dibuat ulang (kembali dari background): sambungkan ulang
                // agar renderer tetap punya jendela yang hidup (gaya Pojav).
                nativeSurface.attached = surf
                NativeBridge.updateSurface(surf)
            }
        }
        onDispose { /* Surface dilepas oleh SurfaceView; native tidak di-release di sini */ }
    }

    // Poll bridge status every 500 ms: LOADING_JVM → CREATING_JVM → RUNNING →
    // FINISHED / FAILED. Stops automatically when this composable leaves composition.
    LaunchedEffect(started) {
        if (!started) return@LaunchedEffect
        while (true) {
            val s = NativeBridge.status()
            if (s.isNotBlank() && s != "Siap." && s != "Ready.") statusText = s
            inGame = CallbackBridge.isCursorGrabbed()
            if (inGame) enteredWorld = true
            delay(200)
        }
    }

    val failed = statusText.startsWith("BELUM_TERSEDIA") || statusText.startsWith("NOT_AVAILABLE") ||
        statusText.startsWith("GAGAL") || statusText.startsWith("FAILED") || statusText.startsWith("Gagal")
    val finished = statusText.startsWith("SELESAI") || statusText.startsWith("FINISHED")
    // Setelah bridge mulai bekerja, JVM hanya bisa dijalankan sekali per proses.
    // Keluar dari GameScreen saat JVM berjalan menghancurkan Surface yang masih
    // dipakai native (aplikasi ikut tertutup tanpa penjelasan), jadi tombol
    // Keluar meminta konfirmasi tutup paksa.
    val running = started && !failed && !finished &&
        !statusText.startsWith("BELUM_TERSEDIA") && !statusText.startsWith("NOT_AVAILABLE") &&
        !statusText.startsWith("SEDANG_BERJALAN") && !statusText.startsWith("ALREADY_RUNNING")
    val requestExit: () -> Unit = { if (running) showExitConfirm = true else onExit() }

    // Saat JVM selesai normal, kembali ke launcher secara otomatis.
    LaunchedEffect(finished) {
        if (finished) onExit()
    }
    // Back: kembali ke launcher bila game belum/tidak berjalan; saat JVM
    // masih berjalan tampilkan konfirmasi tutup paksa (satu JVM per proses).
    BackHandler { requestExit() }

    Box(modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            factory = { ctx ->
                SurfaceView(ctx).apply {
                    holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(holder: SurfaceHolder) {
                            // Ukuran buffer permukaan mengikuti resolusi Setting
                            // (Pojav: refreshSize -> setFixedSize sebelum JVM mulai).
                            runCatching { holder.setFixedSize(winW, winH) }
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
                .onSizeChanged { screenHeightPx = it.height.toFloat() }
                // Area kamera adaptif memakai status grab kursor GLFW
                // (CallbackBridge.onGrabStateChanged dari libpojavexec) —
                // deteksi minimalis & ringan tanpa membaca memori game:
                //  - kursor TIDAK di-grab (menu/GUI Minecraft): sentuhan langsung
                //    = kursor pindah ke titik sentuh + klik kiri; geser jari
                //    menarik kursor dengan tombol kiri tertahan (semua tombol,
                //    slider, dan daftar GUI terjangkau).
                //  - kursor DI-grab (in-game): geser jari hanya memutar kamera
                //    (delta relatif gaya Pojav, TOUCH_MOVE); ketukan tidak
                //    pernah mengklik (tidak ada klik kiri/kanan di game).
                // Jari lain yang menahan tombol kontrol tidak mengganggu drag ini.
                .pointerInput(winW, winH) {
                    val viewW = size.width.coerceAtLeast(1).toFloat()
                    val viewH = size.height.coerceAtLeast(1).toFloat()
                    fun moveCursorTo(pos: Offset) {
                        val nx = (pos.x / viewW).coerceIn(0f, 1f)
                        val ny = (pos.y / viewH).coerceIn(0f, 1f)
                        cursorX = nx * winW.toFloat()
                        cursorY = ny * winH.toFloat()
                        NativeBridge.sendInput(NativeBridge.InputEvent.TOUCH_MOVE, nx, ny, 0f)
                    }
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = true)
                        if (!CallbackBridge.isCursorGrabbed()) {
                            // Mode menu/GUI: kursor ke titik sentuh lalu tombol
                            // kiri ditekan; geser jari menggerakkan kursor;
                            // lepas jari = klik selesai.
                            val trackedId = down.id
                            moveCursorTo(down.position)
                            NativeBridge.sendInput(
                                NativeBridge.InputEvent.TOUCH_DOWN,
                                cursorX / winW.toFloat(), cursorY / winH.toFloat(), 0f,
                            )
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == trackedId }
                                if (change == null || !change.pressed) break
                                moveCursorTo(change.position)
                            }
                            NativeBridge.sendInput(NativeBridge.InputEvent.TOUCH_UP, 0f, 0f, 0f)
                        } else {
                            // Mode in-game: tanpa klik, hanya gerak kamera.
                            var trackedId = down.id
                            var lastPos = down.position
                            while (true) {
                                val event = awaitPointerEvent()
                                val pressedChanges = event.changes.filter { it.pressed }
                                // Menu terbuka di tengah geser (mis. lewat ESC):
                                // jari ini berhenti tanpa mengklik.
                                if (!CallbackBridge.isCursorGrabbed()) break
                                val change = event.changes.firstOrNull { it.id == trackedId }
                                if (change == null || !change.pressed) {
                                    // Jari yang dilacak terangkat: lanjutkan dengan
                                    // jari lain yang masih menekan area kamera tanpa
                                    // delta lompatan.
                                    val next = pressedChanges.firstOrNull() ?: break
                                    trackedId = next.id
                                    lastPos = next.position
                                    continue
                                }
                                val delta = change.position - lastPos
                                lastPos = change.position
                                if (delta.x != 0f || delta.y != 0f) rotateCamera(delta.x, delta.y)
                            }
                        }
                    }
                },
        )

        // EditText tak terlihat untuk tombol Keyboard: menangkap ketikan
        // keyboard virtual Android lalu meneruskannya ke Minecraft.
        AndroidView(
            factory = { ctx ->
                val input = GameTextInputView(ctx)
                input.onActiveChanged = { active -> keyboardActive = active }
                textInputHolder.view = input
                input
            },
            modifier = Modifier.align(Alignment.BottomStart).size(1.dp).alpha(0f),
        )

        // Arah gerak aktif dari joystick/d-pad (keycode GLFW: W A S D).
        val moveKeys = remember { mutableSetOf<Int>() }
        val pressedOverlayKeys = remember { mutableSetOf<Int>() }
        // Tombol mouse (0 = kiri/Attack, 1 = kanan/Interact) yang masih ditekan.
        val pressedMouseButtons = remember { mutableSetOf<Float>() }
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

        // Lepas semua tombol yang masih tertahan saat keluar dari mode
        // in-game (mis. membuka pause/inventory) agar tidak ada key stuck.
        LaunchedEffect(inGame) {
            if (!inGame) {
                pressedOverlayKeys.toList().forEach { code ->
                    NativeBridge.sendInput(NativeBridge.InputEvent.KEY_UP, code.toFloat(), 0f, 0f)
                }
                pressedOverlayKeys.clear()
                pressedMouseButtons.toList().forEach { button ->
                    NativeBridge.sendInput(NativeBridge.InputEvent.MOUSE_UP, button, 0f, 0f)
                }
                pressedMouseButtons.clear()
                updateMoveKeys(0f, 0f)
            }
        }
        // Lepas semua input yang masih tertahan bila GameScreen dilepas.
        DisposableEffect(Unit) {
            onDispose {
                runCatching {
                    pressedOverlayKeys.forEach { code ->
                        NativeBridge.sendInput(NativeBridge.InputEvent.KEY_UP, code.toFloat(), 0f, 0f)
                    }
                    pressedMouseButtons.forEach { button ->
                        NativeBridge.sendInput(NativeBridge.InputEvent.MOUSE_UP, button, 0f, 0f)
                    }
                    moveKeys.forEach { code ->
                        NativeBridge.sendInput(NativeBridge.InputEvent.KEY_UP, code.toFloat(), 0f, 0f)
                    }
                }
            }
        }

        // Di menu utama Minecraft overlay penuh disembunyikan, KECUALI tombol
        // Keyboard (bila diaktifkan di fitur) yang tetap tampil agar keyboard
        // virtual bisa dibuka untuk mengisi kolom teks di menu. Setelah pernah
        // masuk dunia, saat inventory/GUI terbuka tombol Inventory dan Pause
        // ikut tampil agar pemain bisa keluar dari inventory kapan saja.
        val menuFeatures = mutableSetOf<OverlayFeature>()
        if (OverlayFeature.KEYBOARD in visibleFeatures) menuFeatures.add(OverlayFeature.KEYBOARD)
        if (enteredWorld) {
            menuFeatures.add(OverlayFeature.INVENTORY)
            menuFeatures.add(OverlayFeature.PAUSE)
        }
        if (inGame || menuFeatures.isNotEmpty()) {
        // Overlay sentuh aktif — event diteruskan ke bridge, BUKAN hilang.
        TouchOverlay(
            theme = theme,
            visibleFeatures = if (inGame) visibleFeatures else menuFeatures,
            activeFeatures = if (keyboardActive) setOf(OverlayFeature.KEYBOARD) else emptySet<OverlayFeature>(),
            onButton = { feature, pressed ->
                when (feature) {
                    // Gerak & hotbar ditangani lewat onJoystick/onHotbarSlot.
                    OverlayFeature.JOYSTICK, OverlayFeature.DPAD,
                    OverlayFeature.CAMERA_GESTURE -> Unit
                    // Tombol keyboard virtual: buka/tutup keyboard Android.
                    OverlayFeature.KEYBOARD -> if (pressed) textInputHolder.view?.toggleInput()
                    OverlayFeature.ATTACK, OverlayFeature.INTERACT -> {
                        // Klik kiri (Attack) / klik kanan (Interact) di posisi kursor.
                        val button = if (feature == OverlayFeature.ATTACK) 0f else 1f
                        if (pressed) pressedMouseButtons.add(button) else pressedMouseButtons.remove(button)
                        NativeBridge.sendInput(
                            if (pressed) NativeBridge.InputEvent.MOUSE_DOWN else NativeBridge.InputEvent.MOUSE_UP,
                            button, 0f, 0f,
                        )
                    }
                    else -> {
                        // Keycode GLFW (dipakai LWJGL/Pojav).
                        val code: Int? = when (feature) {
                            OverlayFeature.JUMP -> 32        // Space
                            OverlayFeature.SNEAK -> 340      // Left Shift
                            OverlayFeature.SPRINT -> 341     // Left Control
                            OverlayFeature.INVENTORY -> 69   // E
                            OverlayFeature.CHAT -> 84        // T
                            OverlayFeature.DROP -> 81        // Q
                            OverlayFeature.PAUSE -> 256      // Esc
                            OverlayFeature.PERSPECTIVE -> 294 // F5
                            OverlayFeature.DEBUG -> 292      // F3
                            OverlayFeature.COMMAND -> 47     // Slash (/)
                            else -> null
                        }
                        if (code != null) {
                            if (pressed) pressedOverlayKeys.add(code) else pressedOverlayKeys.remove(code)
                            NativeBridge.sendInput(
                                if (pressed) NativeBridge.InputEvent.KEY_DOWN else NativeBridge.InputEvent.KEY_UP,
                                code.toFloat(), 0f, 0f,
                            )
                        }
                    }
                }
            },
            customButtons = if (inGame) customButtons else emptyList(),
            onCustomButton = { btn, pressed ->
                if (btn.keyCode > 0) {
                    if (pressed) pressedOverlayKeys.add(btn.keyCode) else pressedOverlayKeys.remove(btn.keyCode)
                    NativeBridge.sendInput(
                        if (pressed) NativeBridge.InputEvent.KEY_DOWN else NativeBridge.InputEvent.KEY_UP,
                        btn.keyCode.toFloat(), 0f, 0f,
                    )
                }
            },
            onJoystick = { dx, dy -> updateMoveKeys(dx, dy) },
            onCameraDrag = rotateCamera,
            onHotbarSlot = { slot ->
                // Slot 1..9 = keycode GLFW 49..57 (tekan lalu lepas).
                val code = 48 + slot.coerceIn(1, 9)
                NativeBridge.sendInput(NativeBridge.InputEvent.KEY_DOWN, code.toFloat(), 0f, 0f)
                NativeBridge.sendInput(NativeBridge.InputEvent.KEY_UP, code.toFloat(), 0f, 0f)
            },
            // Di menu, zona transparan hotbar bawah-tengah dimatikan agar
            // sentuhan lolos ke tombol Minecraft (Create New World, Cancel, dll).
            hotbarTapEnabled = inGame,
            hotbarWidthFraction = hotbarWidthFraction,
            hotbarHeightFraction = hotbarHeightFraction,
        )
        }

        // Kontrol musik di dalam game: tombol musik di kanan atas membuka panel
        // ganti lagu, putar/jeda, berhenti, geser posisi, dan volume.
        musicController?.let { controller ->
            InGameMusicControls(
                controller = controller,
                modifier = Modifier.fillMaxSize(),
            )
        }

        // Status jujur bila bridge menolak/gagal (tidak pernah disamarkan).
        // Bar status/Exit di atas layar sudah dihapus; saat game selesai
        // normal layar otomatis kembali ke launcher.
        if (failed) {
            Card(
                Modifier.align(Alignment.Center).padding(20.dp),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.98f)),
                border = BorderStroke(2.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)),
            ) {
                Column(Modifier.padding(16.dp)) {
                    Text(
                        "Game could not start",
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
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "Open the Instance tab, select an instance, then press Play.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(10.dp))
                    Button(onClick = onExit) { IconLabel(MinimalIconKind.BACK, "Back to Launcher") }
                }
            }
        }
        if (showExitConfirm) {
            AlertDialog(
                onDismissRequest = { showExitConfirm = false },
                title = { Text("Exit game?") },
                text = {
                    Text(
                        "The Minecraft JVM is still running and can only run once per process. " +
                            "Use the game's own Quit menu to return to the launcher. " +
                            "Forcing exit now closes the app; unsaved game progress may be lost."
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        showExitConfirm = false
                        android.os.Process.killProcess(android.os.Process.myPid())
                    }) { Text("Force Close") }
                },
                dismissButton = {
                    TextButton(onClick = { showExitConfirm = false }) { Text("Cancel") }
                },
            )
        }
    }
}


/** Wadah referensi surface yang sudah disambungkan ke bridge native. */
private class NativeSurfaceHolder {
    var attached: android.view.Surface? = null
}

// Status bridge yang menandakan sesi JVM masih berjalan di proses ini.
private val RUNNING_STATUS_PREFIXES = listOf(
    "STARTING", "PREPARING", "LOADING_JVM", "CREATING_JVM", "RUNNING", "ALREADY_RUNNING",
    "MEMULAI", "MENYIAPKAN", "MEMUAT_JVM", "MEMBUAT_JVM", "MENJALANKAN", "SEDANG_BERJALAN",
)

/** Wadah referensi EditText keyboard virtual (bukan state Compose). */
private class TextInputHolder {
    var view: GameTextInputView? = null
}

/** Cari Activity induk dari Context (Compose LocalContext bisa berupa wrapper). */
private fun findActivity(context: Context?): Activity? {
    var ctx = context
    while (ctx is ContextWrapper) {
        if (ctx is Activity) return ctx
        ctx = ctx.baseContext
    }
    return null
}

/**
 * Skala GUI otomatis Minecraft: skala bulat terbesar yang masih memenuhi
 * lebar >= 320 dan tinggi >= 240 GUI px (logika vanilla calculateScale).
 */
private fun autoGuiScale(winW: Int, winH: Int): Int {
    var scale = 1
    while (winW / (scale + 1) >= 320 && winH / (scale + 1) >= 240) scale++
    return scale
}

/** Baca guiScale dari options.txt instance (0/tidak ada = auto). */
private fun readGuiScale(gameDir: String?, winW: Int, winH: Int): Int {
    val auto = autoGuiScale(winW, winH)
    if (gameDir.isNullOrBlank()) return auto
    val options = java.io.File(gameDir, "options.txt")
    var saved: Int? = null
    try {
        if (options.isFile) {
            options.bufferedReader().use { reader ->
                var line = reader.readLine()
                while (line != null) {
                    if (line.startsWith("guiScale:")) {
                        saved = line.substringAfter("guiScale:").trim().toIntOrNull()
                        break
                    }
                    line = reader.readLine()
                }
            }
        }
    } catch (_: Exception) {
        saved = null
    }
    val scale = saved
    return if (scale != null && scale > 0) scale.coerceIn(1, 16) else auto
}

/** Format durasi ms menjadi mm:ss untuk panel musik di game. */
private fun formatMusicMs(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val m = totalSec / 60
    val s = totalSec % 60
    return m.toString().padStart(2, '0') + ":" + s.toString().padStart(2, '0')
}

/**
 * Panel musik ringkas di dalam layar game.
 * Tombol musik kecil (bisa digeser, posisinya tersimpan) membuka panel berisi
 * judul/artis, previous, play/pause, next, stop, seek, volume, dan pencarian.
 */
@Composable
private fun InGameMusicControls(
    controller: MusicPlayerController,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val state by controller.state.collectAsState()
    var expanded by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    // Posisi pusat tombol musik sebagai fraksi layar (0..1); null = kanan atas.
    var pillPos by remember { mutableStateOf(ControlPrefs.loadMusicPillPosition(context)) }
    var pillSize by remember { mutableStateOf(IntSize.Zero) }
    val density = LocalDensity.current
    val keyboardController = LocalSoftwareKeyboardController.current

    BoxWithConstraints(modifier.fillMaxSize()) {
        val screenW = constraints.maxWidth.coerceAtLeast(1).toFloat()
        val screenH = constraints.maxHeight.coerceAtLeast(1).toFloat()
        val pillW = pillSize.width.coerceAtLeast(1).toFloat()
        val pillH = pillSize.height.coerceAtLeast(1).toFloat()
        val pillFx = pillPos?.first?.takeIf { it.isFinite() } ?: 0.93f
        val pillFy = pillPos?.second?.takeIf { it.isFinite() } ?: 0.06f
        val centerX = (pillFx * screenW).coerceIn(
            pillW / 2f, (screenW - pillW / 2f).coerceAtLeast(pillW / 2f),
        )
        val centerY = (pillFy * screenH).coerceIn(
            pillH / 2f, (screenH - pillH / 2f).coerceAtLeast(pillH / 2f),
        )
        val marginPx = with(density) { 4.dp.toPx() }
        if (!expanded) {
            Row(
                Modifier
                    .offset {
                        IntOffset(
                            (centerX - pillW / 2f).roundToInt(),
                            (centerY - pillH / 2f).roundToInt(),
                        )
                    }
                    .onSizeChanged { pillSize = it }
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color.Black.copy(alpha = 0.62f))
                    .pointerInput(screenW, screenH) {
                        val slop = viewConfiguration.touchSlop
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = true)
                            down.consume()
                            val startX = (pillPos?.first?.takeIf { it.isFinite() } ?: 0.93f) * screenW
                            val startY = (pillPos?.second?.takeIf { it.isFinite() } ?: 0.06f) * screenH
                            var dragging = false
                            var totalX = 0f
                            var totalY = 0f
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed) {
                                    change.consume()
                                    break
                                }
                                val delta = change.position - change.previousPosition
                                totalX += delta.x
                                totalY += delta.y
                                if (!dragging && hypot(totalX, totalY) > slop) dragging = true
                                if (dragging) {
                                    change.consume()
                                    val halfW = pillSize.width / 2f
                                    val halfH = pillSize.height / 2f
                                    val nx = (startX + totalX).coerceIn(
                                        halfW, (screenW - halfW).coerceAtLeast(halfW),
                                    )
                                    val ny = (startY + totalY).coerceIn(
                                        halfH, (screenH - halfH).coerceAtLeast(halfH),
                                    )
                                    pillPos = (nx / screenW) to (ny / screenH)
                                }
                            }
                            if (dragging) {
                                pillPos?.takeIf { p -> p.first.isFinite() && p.second.isFinite() }
                                    ?.let { ControlPrefs.saveMusicPillPosition(context, it.first, it.second) }
                            } else {
                                expanded = true
                            }
                        }
                    }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MinimalIcon(MinimalIconKind.MUSIC, Modifier.size(18.dp), Color.White)
                Spacer(Modifier.width(6.dp))
                Text(
                    state.title?.takeIf { it.isNotBlank() } ?: "Music",
                    color = Color.White,
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    modifier = Modifier.widthIn(max = 150.dp),
                )
            }
        } else {
            val cardWpx = with(density) { 340.dp.toPx() }
            val cardHpx = with(density) { 330.dp.toPx() }
            val cardX = (centerX - cardWpx / 2f).coerceIn(0f, (screenW - cardWpx).coerceAtLeast(0f))
            val cardY = (centerY + pillH / 2f + marginPx).coerceIn(0f, (screenH - cardHpx).coerceAtLeast(0f))
            Card(
                Modifier
                    .offset { IntOffset(cardX.roundToInt(), cardY.roundToInt()) }
                    .width(340.dp).heightIn(max = 330.dp)
                    // Setelah anak-anak panel (tombol/slider/scroll) memproses Main pass,
                    // telan sisa sentuhan agar tidak bocor ke overlay/kamera/game di belakang.
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent()
                                event.changes.forEach { change ->
                                    if (!change.isConsumed) change.consume()
                                }
                            }
                        }
                    },
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = Color.Black.copy(alpha = 0.84f)),
            ) {
                Column(
                    Modifier.padding(10.dp).verticalScroll(rememberScrollState())
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        MinimalIcon(MinimalIconKind.MUSIC, Modifier.size(14.dp), Color.White)
                        Spacer(Modifier.width(6.dp))
                        Text(
                            state.title ?: "No track yet",
                            color = Color.White,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = {
                            keyboardController?.hide()
                            expanded = false
                        }) { Text("Close", color = Color.White) }
                    }
                    state.artist?.let { artist ->
                        Text(
                            artist,
                            color = Color.White.copy(alpha = 0.75f),
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                        )
                    }
                    if (state.resolving) {
                        Spacer(Modifier.height(4.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(
                                Modifier.size(14.dp), strokeWidth = 2.dp, color = Color.White,
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                "Fetching YouTube Music stream…",
                                color = Color.White,
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                    }
                    if (state.isBuffering && !state.resolving) {
                        Spacer(Modifier.height(4.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(
                                Modifier.size(14.dp), strokeWidth = 2.dp, color = Color.White,
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                "Buffering…",
                                color = Color.White,
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                    }
                    val safePosMs = state.positionMs.coerceAtLeast(0L)
                    val safeDurMs = state.durationMs.coerceAtLeast(0L)
                    val durSec = (safeDurMs / 1000f).coerceAtLeast(0f)
                    val maxDur = if (durSec > 0f) durSec else 1f
                    Slider(
                        value = (safePosMs / 1000f).coerceIn(0f, maxDur),
                        onValueChange = { v -> controller.seekTo((v * 1000f).toLong()) },
                        valueRange = 0f..maxDur,
                        enabled = state.durationMs > 0 && !state.resolving,
                    )
                    Row(Modifier.fillMaxWidth()) {
                        Text(
                            formatMusicMs(safePosMs),
                            color = Color.White.copy(alpha = 0.75f),
                            style = MaterialTheme.typography.labelSmall,
                        )
                        Spacer(Modifier.weight(1f))
                        Text(
                            formatMusicMs(safeDurMs),
                            color = Color.White.copy(alpha = 0.75f),
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        val hasTracks = state.tracks.isNotEmpty()
                        val compact = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                        OutlinedButton(
                            onClick = { controller.prev() },
                            enabled = hasTracks && !state.resolving,
                            contentPadding = compact,
                        ) { MinimalIcon(MinimalIconKind.PREV, Modifier.size(16.dp), MaterialTheme.colorScheme.onSurface) }
                        Spacer(Modifier.width(4.dp))
                        Button(
                            onClick = { controller.toggle() },
                            enabled = hasTracks && !state.resolving,
                            contentPadding = compact,
                        ) {
                            MinimalIcon(
                                if (state.isPlaying || state.isBuffering) MinimalIconKind.PAUSE else MinimalIconKind.PLAY,
                                Modifier.size(16.dp),
                            )
                        }
                        Spacer(Modifier.width(4.dp))
                        OutlinedButton(
                            onClick = { controller.next() },
                            enabled = hasTracks && !state.resolving,
                            contentPadding = compact,
                        ) { MinimalIcon(MinimalIconKind.NEXT, Modifier.size(16.dp), MaterialTheme.colorScheme.onSurface) }
                        Spacer(Modifier.width(4.dp))
                        OutlinedButton(
                            onClick = { controller.stop() },
                            enabled = state.isPlaying || state.isBuffering || state.resolving || state.positionMs > 0,
                            contentPadding = compact,
                        ) { MinimalIcon(MinimalIconKind.STOP, Modifier.size(16.dp), MaterialTheme.colorScheme.onSurface) }
                    }
                    Spacer(Modifier.height(4.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Vol", color = Color.White, style = MaterialTheme.typography.labelSmall)
                        val safeVolume = if (state.volume.isFinite()) state.volume.coerceIn(0f, 1f) else 0.8f
                        Slider(
                            value = safeVolume,
                            onValueChange = { v -> if (v.isFinite()) controller.setVolume(v) },
                            valueRange = 0f..1f,
                            modifier = Modifier.weight(1f).padding(horizontal = 6.dp),
                        )
                        Text(
                            (safeVolume * 100).roundToInt().toString() + "%",
                            color = Color.White,
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                    state.error?.let { err ->
                        Spacer(Modifier.height(2.dp))
                        Text(err, color = Color(0xFFFF8A80), style = MaterialTheme.typography.labelSmall)
                    }
                    Spacer(Modifier.height(6.dp))
                    // ── Cari lagu di YouTube Music langsung dari dalam game ──
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = query,
                            onValueChange = { query = it },
                            singleLine = true,
                            enabled = !state.searching,
                            placeholder = {
                                Text(
                                    "Search songs/artists…",
                                    color = Color.White.copy(alpha = 0.6f),
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            },
                            textStyle = MaterialTheme.typography.labelSmall.copy(color = Color.White),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedTextColor = Color.White,
                                unfocusedTextColor = Color.White,
                                disabledTextColor = Color.White.copy(alpha = 0.6f),
                                cursorColor = Color.White,
                                focusedBorderColor = Color.White,
                                unfocusedBorderColor = Color.White.copy(alpha = 0.45f),
                                disabledBorderColor = Color.White.copy(alpha = 0.25f),
                                focusedContainerColor = Color.Transparent,
                                unfocusedContainerColor = Color.Transparent,
                                disabledContainerColor = Color.Transparent,
                            ),
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(4.dp))
                        Button(
                            onClick = { controller.search(query) },
                            enabled = !state.searching,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        ) { if (state.searching) Text("…") else MinimalIcon(MinimalIconKind.SEARCH, Modifier.size(16.dp)) }
                    }
                    if (state.searching) {
                        Spacer(Modifier.height(4.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(
                                Modifier.size(14.dp), strokeWidth = 2.dp, color = Color.White,
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                "Searching YouTube Music…",
                                color = Color.White,
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                    }
                    if (state.results.isNotEmpty()) {
                        Spacer(Modifier.height(4.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "YouTube Music results (" + state.results.size + ")",
                                color = Color.White,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = { controller.clearSearch() }) {
                                Text("Close", color = Color.White, style = MaterialTheme.typography.labelSmall)
                            }
                        }
                        LazyColumn(
                            Modifier.fillMaxWidth().heightIn(max = 150.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            itemsIndexed(
                                state.results,
                                key = { idx, tr -> "g:" + idx + ":" + tr.videoId },
                            ) { _, track ->
                                val inPlaylist = state.tracks.any { it.videoId == track.videoId }
                                Row(
                                    Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            track.title,
                                            color = Color.White,
                                            style = MaterialTheme.typography.labelSmall,
                                            maxLines = 1,
                                        )
                                        val meta = listOf(track.artist, formatMusicMs(track.durationMs))
                                            .filter { it.isNotBlank() }
                                            .joinToString(" · ")
                                        Text(
                                            meta,
                                            color = Color.White.copy(alpha = 0.65f),
                                            style = MaterialTheme.typography.labelSmall,
                                            maxLines = 1,
                                        )
                                    }
                                    TextButton(
                                        onClick = { controller.playTrack(track) },
                                        enabled = !state.resolving,
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                    ) { MinimalIcon(MinimalIconKind.PLAY, Modifier.size(16.dp), Color.White) }
                                    TextButton(
                                        onClick = { controller.addToPlaylist(track) },
                                        enabled = !inPlaylist,
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                    ) {
                                        MinimalIcon(
                                            if (inPlaylist) MinimalIconKind.CHECK else MinimalIconKind.PLUS,
                                            Modifier.size(16.dp), Color.White,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    if (state.tracks.isNotEmpty()) {
                        Spacer(Modifier.height(2.dp))
                        Text(
                            "Playlist: " + state.tracks.size + " tracks · switch with previous / next",
                            color = Color.White.copy(alpha = 0.65f),
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
            }
        }
    }
}
