package com.axel.launcher.feature.touchcontrol

import android.view.KeyEvent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.serialization.Serializable

/** Fitur overlay yang bisa ditampilkan/disembunyikan per tema & profil. */
@Serializable
enum class OverlayFeature {
    JOYSTICK, DPAD, JUMP, SNEAK, SPRINT, ATTACK, INTERACT, CAMERA_GESTURE, INVENTORY,
    // Tombol tambahan yang bisa ditambahkan pengguna lewat menu Setting > Kontrol
    // atau tombol "Add button" di editor kontrol layar penuh.
    CHAT, DROP, PERSPECTIVE, PAUSE, DEBUG, COMMAND, KEYBOARD;

    companion object {
        /**
         * Kontrol default: ESC, F3, F5, Command (/), Keyboard virtual,
         * joystick, klik kiri (Attack), klik kanan (Interact), lompat,
         * jongkok, dan inventori.
         */
        val defaultVisible: Set<OverlayFeature> = setOf(
            JOYSTICK, ATTACK, INTERACT, JUMP, SNEAK, INVENTORY,
            PAUSE, DEBUG, PERSPECTIVE, COMMAND, KEYBOARD,
        )
        /** Tombol opsional yang belum tampil default dan bisa ditambahkan pengguna. */
        val extraButtons: Set<OverlayFeature> = entries.toSet() - defaultVisible
    }
}

/**
 * Tema kontrol sentuh. Posisi/ukuran/transparansi tiap tombol disimpan
 * sebagai data (bukan state Compose yang hilang), sehingga bisa
 * dikustomisasi pengguna dan bertahan antar sesi.
 */
@Serializable
data class ControlButtonLayout(
    val feature: OverlayFeature,
    val offsetXFraction: Float = 0f,   // -1..1 relatif terhadap jangkar
    val offsetYFraction: Float = 0f,
    val sizeDp: Float = 64f,
    val opacity: Float = 1f,
)

@Serializable
data class OverlayTheme(
    val id: String,
    val displayName: String,
    val containerColorArgb: Long,      // 0xAARRGGBB
    val accentColorArgb: Long,
    val iconTintArgb: Long,
    val cornerRadiusDp: Float = 18f,
    val showBackdropBlur: Boolean = true, // dimatikan di Potato Mode
    val layouts: List<ControlButtonLayout> = defaultLayout(),
) {
    val container: Color get() = Color(containerColorArgb)
    val accent: Color get() = Color(accentColorArgb)
    val iconTint: Color get() = Color(iconTintArgb)
    fun layoutFor(f: OverlayFeature): ControlButtonLayout =
        layouts.firstOrNull { it.feature == f } ?: ControlButtonLayout(f)
    fun withLayout(updated: ControlButtonLayout) =
        copy(layouts = layouts.filterNot { it.feature == updated.feature } + updated)

    companion object {
        fun defaultLayout(): List<ControlButtonLayout> = listOf(
            // Joystick besar kiri-bawah.
            ControlButtonLayout(OverlayFeature.JOYSTICK, -0.68f, 0.16f, 160f),
            // Klik kiri (Attack/pedang) & klik kanan (Interact/bidik).
            ControlButtonLayout(OverlayFeature.ATTACK, 0.43f, 0.52f, 66f),
            ControlButtonLayout(OverlayFeature.INTERACT, 0.84f, 0.62f, 72f),
            // Kolom kanan: Jump (↑), Sneak (↓).
            ControlButtonLayout(OverlayFeature.JUMP, 0.84f, -0.78f, 72f),
            ControlButtonLayout(OverlayFeature.SNEAK, 0.84f, -0.10f, 72f),
            // Inventori di kiri atas, sejajar joystick.
            ControlButtonLayout(OverlayFeature.INVENTORY, -0.68f, -0.70f, 60f),
            // Baris atas: ESC, Command (/), F3, F5.
            ControlButtonLayout(OverlayFeature.PAUSE, -0.97f, -0.85f, 48f),
            ControlButtonLayout(OverlayFeature.COMMAND, -0.30f, -0.85f, 52f),
            ControlButtonLayout(OverlayFeature.DEBUG, 0.12f, -0.85f, 52f),
            ControlButtonLayout(OverlayFeature.PERSPECTIVE, 0.62f, -0.85f, 52f),
            // Keyboard virtual Android (tetap tampil juga saat di menu).
            ControlButtonLayout(OverlayFeature.KEYBOARD, 0.37f, -0.85f, 52f),
            // Tombol opsional (tersembunyi sampai ditambahkan pengguna).
            ControlButtonLayout(OverlayFeature.SPRINT, 0.43f, -0.30f, 66f),
            ControlButtonLayout(OverlayFeature.DPAD, -0.68f, 0.16f, 140f),
            ControlButtonLayout(OverlayFeature.CAMERA_GESTURE, 0f, 0f, 48f, 0.6f),
            ControlButtonLayout(OverlayFeature.CHAT, -0.55f, -0.85f, 50f),
            ControlButtonLayout(OverlayFeature.DROP, -0.12f, -0.85f, 50f),
        )

        /** Nebula — ungu/biru galaksi, glow lembut, blur aktif. */
        val Nebula = OverlayTheme(
            id = "nebula", displayName = "Nebula",
            containerColorArgb = 0x803B2F63, accentColorArgb = 0xFFB388FF,
            iconTintArgb = 0xFFEDE7FF, cornerRadiusDp = 22f, showBackdropBlur = true,
        )
        /** Kosmik — hitam antariksa dengan aksen sian & bintang halus. */
        val Kosmik = OverlayTheme(
            id = "kosmik", displayName = "Kosmik",
            containerColorArgb = 0xCC05070D, accentColorArgb = 0xFF22D3EE,
            iconTintArgb = 0xFFCFFAFE, cornerRadiusDp = 14f, showBackdropBlur = true,
        )
        /** Minimal — polos, kontras tinggi, tanpa efek (aman HP kentang). */
        val Minimal = OverlayTheme(
            id = "minimal", displayName = "Minimal",
            containerColorArgb = 0x99000000, accentColorArgb = 0xFFFFFFFF,
            iconTintArgb = 0xFFFFFFFF, cornerRadiusDp = 12f, showBackdropBlur = false,
        )

        val all = listOf(Nebula, Kosmik, Minimal)
        fun byId(id: String) = all.firstOrNull { it.id == id } ?: Minimal
    }
}

/** Profil overlay untuk Potato Mode: blur mati, fitur berat dikurangi. */
fun OverlayTheme.potatoAdjusted(potato: Boolean): OverlayTheme =
    if (!potato) this else copy(
        showBackdropBlur = false,
        layouts = layouts.map { it.copy(opacity = it.opacity.coerceAtMost(0.85f)) }
            .filterNot { it.feature == OverlayFeature.CAMERA_GESTURE },
    )

val ControlButtonLayout.size: Dp get() = sizeDp.dp

/** Batas jumlah tombol kustom agar overlay tidak penuh. */
const val MAX_CUSTOM_BUTTONS = 12

/**
 * Tombol overlay buatan pengguna dengan keybind sendiri (keycode GLFW yang
 * sama dengan yang dikirim ke bridge native). Posisi/ukuran/transparansi
 * disimpan seperti [ControlButtonLayout].
 */
@Serializable
data class CustomButton(
    val id: String,
    val label: String,
    val keyCode: Int,
    val offsetXFraction: Float = 0f,
    val offsetYFraction: Float = 0f,
    val sizeDp: Float = 56f,
    val opacity: Float = 1f,
)

val CustomButton.keyName: String get() = KeyBindings.nameFor(keyCode)

/** Daftar keybind yang bisa dipilih + pemetaan keycode Android ke GLFW. */
object KeyBindings {
    data class KeyChoice(val code: Int, val name: String)

    val presets: List<KeyChoice> = buildList {
        add(KeyChoice(32, "Space"))
        add(KeyChoice(340, "L-Shift"))
        add(KeyChoice(341, "L-Ctrl"))
        add(KeyChoice(342, "L-Alt"))
        add(KeyChoice(258, "Tab"))
        add(KeyChoice(257, "Enter"))
        add(KeyChoice(256, "Esc"))
        add(KeyChoice(259, "Bksp"))
        add(KeyChoice(261, "Del"))
        add(KeyChoice(260, "Ins"))
        add(KeyChoice(268, "Home"))
        add(KeyChoice(269, "End"))
        add(KeyChoice(266, "PgUp"))
        add(KeyChoice(267, "PgDn"))
        add(KeyChoice(265, "Up"))
        add(KeyChoice(264, "Down"))
        add(KeyChoice(263, "Left"))
        add(KeyChoice(262, "Right"))
        for (i in 1..12) add(KeyChoice(289 + i, "F" + i))
        for (c in 'A'..'Z') add(KeyChoice(c.code, c.toString()))
        for (d in '0'..'9') add(KeyChoice(d.code, d.toString()))
        val punct = listOf(
            39 to "'", 44 to ",", 45 to "-", 46 to ".", 47 to "/",
            59 to ";", 61 to "=", 91 to "[", 92 to "\\", 93 to "]", 96 to "`",
        )
        for ((code, name) in punct) add(KeyChoice(code, name))
    }

    fun nameFor(code: Int): String = presets.firstOrNull { it.code == code }?.name ?: "Key " + code

    /** Keycode GLFW (dipakai LWJGL/bridge native) dari keycode Android. */
    fun fromAndroidKeyCode(keyCode: Int): Int? = when {
        keyCode in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z ->
            65 + (keyCode - KeyEvent.KEYCODE_A)
        keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 ->
            48 + (keyCode - KeyEvent.KEYCODE_0)
        keyCode in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 ->
            290 + (keyCode - KeyEvent.KEYCODE_F1)
        else -> when (keyCode) {
            KeyEvent.KEYCODE_SPACE -> 32
            KeyEvent.KEYCODE_TAB -> 258
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> 257
            KeyEvent.KEYCODE_ESCAPE -> 256
            KeyEvent.KEYCODE_DEL -> 259
            KeyEvent.KEYCODE_FORWARD_DEL -> 261
            KeyEvent.KEYCODE_INSERT -> 260
            KeyEvent.KEYCODE_MOVE_HOME -> 268
            KeyEvent.KEYCODE_MOVE_END -> 269
            KeyEvent.KEYCODE_PAGE_UP -> 266
            KeyEvent.KEYCODE_PAGE_DOWN -> 267
            KeyEvent.KEYCODE_DPAD_UP -> 265
            KeyEvent.KEYCODE_DPAD_DOWN -> 264
            KeyEvent.KEYCODE_DPAD_LEFT -> 263
            KeyEvent.KEYCODE_DPAD_RIGHT -> 262
            KeyEvent.KEYCODE_SHIFT_LEFT -> 340
            KeyEvent.KEYCODE_SHIFT_RIGHT -> 344
            KeyEvent.KEYCODE_CTRL_LEFT -> 341
            KeyEvent.KEYCODE_CTRL_RIGHT -> 345
            KeyEvent.KEYCODE_ALT_LEFT -> 342
            KeyEvent.KEYCODE_ALT_RIGHT -> 346
            KeyEvent.KEYCODE_APOSTROPHE -> 39
            KeyEvent.KEYCODE_COMMA -> 44
            KeyEvent.KEYCODE_MINUS -> 45
            KeyEvent.KEYCODE_PERIOD -> 46
            KeyEvent.KEYCODE_SLASH -> 47
            KeyEvent.KEYCODE_SEMICOLON -> 59
            KeyEvent.KEYCODE_EQUALS -> 61
            KeyEvent.KEYCODE_LEFT_BRACKET -> 91
            KeyEvent.KEYCODE_BACKSLASH -> 92
            KeyEvent.KEYCODE_RIGHT_BRACKET -> 93
            KeyEvent.KEYCODE_GRAVE -> 96
            else -> null
        }
    }
}

/** Posisi awal tombol kustom baru (berjajar di area tengah, tidak menumpuk). */
fun defaultCustomPosition(index: Int): Pair<Float, Float> {
    val slots = listOf(
        -0.30f to -0.45f, -0.05f to -0.45f, 0.20f to -0.45f,
        -0.30f to 0.05f, -0.05f to 0.05f, 0.20f to 0.05f,
        -0.30f to 0.55f, -0.05f to 0.55f, 0.20f to 0.55f,
        -0.55f to 0.55f, 0.45f to 0.55f, 0.45f to 0.05f,
    )
    return slots[((index % slots.size) + slots.size) % slots.size]
}

