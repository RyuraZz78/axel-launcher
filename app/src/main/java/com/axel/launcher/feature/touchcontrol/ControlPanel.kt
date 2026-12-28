package com.axel.launcher.feature.touchcontrol

import android.graphics.drawable.ColorDrawable
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.axel.launcher.feature.ui.IconLabel
import com.axel.launcher.feature.ui.MinimalIcon
import com.axel.launcher.feature.ui.MinimalIconKind

/**
 * Panel kustomisasi kontrol sentuh:
 * - pilih tema (Nebula/Kosmik/Minimal), ukuran & transparansi tombol,
 * - geser tombol langsung di pratinjau (posisi disimpan ke tema),
 * - tambah/hapus tombol overlay (termasuk tombol tambahan CHAT/DROP/F5/ESC).
 * Pratinjau memakai TouchOverlay yang sama persis dengan overlay game.
 * Semua perubahan diteruskan lewat onThemeChanged/onFeaturesChanged; pemanggil
 * yang menyimpan ke prefs (lihat ControlPrefs).
 */
@Composable
fun ControlPanel(
    theme: OverlayTheme,
    visibleFeatures: Set<OverlayFeature>,
    onThemeChanged: (OverlayTheme) -> Unit,
    onFeaturesChanged: (Set<OverlayFeature>) -> Unit,
    modifier: Modifier = Modifier,
) {
    val jumpSize = theme.layouts.firstOrNull { it.feature == OverlayFeature.JUMP }?.sizeDp ?: 72f
    val opacity = theme.layouts.firstOrNull { it.feature == OverlayFeature.JUMP }?.opacity ?: 1f
    var editorOpen by remember { mutableStateOf(false) }
    // Selalu baca tema & callback TERBARU di dalam gestur geser (mencegah posisi
    // "macet"/mundur karena closure lama yang tertangkap pointerInput).
    val themeState = rememberUpdatedState(theme)
    val onThemeState = rememberUpdatedState(onThemeChanged)

    Column(modifier.fillMaxWidth()) {
        Text("Touch Controls", style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
        Spacer(Modifier.height(4.dp))
        Text(
            "Press and drag buttons to move them (they follow your finger). Changes are saved automatically.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        Button(
            onClick = { editorOpen = true },
            modifier = Modifier.fillMaxWidth(),
        ) { IconLabel(MinimalIconKind.EXPAND, "Full-Screen Control Editor") }
        Spacer(Modifier.height(10.dp))

        Text("Theme", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface)
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OverlayTheme.all.forEach { t ->
                FilterChip(
                    selected = theme.id == t.id,
                    onClick = {
                        onThemeChanged(
                            theme.copy(
                                id = t.id, displayName = t.displayName,
                                containerColorArgb = t.containerColorArgb, accentColorArgb = t.accentColorArgb,
                                iconTintArgb = t.iconTintArgb, cornerRadiusDp = t.cornerRadiusDp,
                                showBackdropBlur = t.showBackdropBlur,
                            )
                        )
                    },
                    label = { Text(t.displayName) },
                )
            }
        }

        Spacer(Modifier.height(8.dp))
        Text("JUMP button size: ${jumpSize.toInt()}dp", style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurface)
        Slider(
            value = jumpSize,
            onValueChange = { v ->
                onThemeChanged(theme.copy(layouts = theme.layouts.map {
                    if (it.feature == OverlayFeature.JUMP) it.copy(sizeDp = v) else it
                }))
            },
            valueRange = 48f..110f,
        )
        Text("Opacity: ${(opacity * 100).toInt()}%", style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurface)
        Slider(
            value = opacity,
            onValueChange = { v ->
                onThemeChanged(theme.copy(layouts = theme.layouts.map { it.copy(opacity = v) }))
            },
            valueRange = 0.35f..1f,
        )

        Spacer(Modifier.height(4.dp))
        Text("Show / hide buttons", style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurface)
        Spacer(Modifier.height(6.dp))
        val mainFeatures = OverlayFeature.entries.filterNot { it in OverlayFeature.extraButtons }
        mainFeatures.chunked(5).forEach { rowFeatures ->
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                rowFeatures.forEach { f ->
                    val on = f in visibleFeatures
                    FilterChip(
                        selected = on,
                        onClick = { onFeaturesChanged(if (on) visibleFeatures - f else visibleFeatures + f) },
                        label = { Text(featureLabel(f)) },
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
        }
        Text("Extra buttons", style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(4.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            OverlayFeature.extraButtons.forEach { f ->
                val on = f in visibleFeatures
                FilterChip(
                    selected = on,
                    onClick = { onFeaturesChanged(if (on) visibleFeatures - f else visibleFeatures + f) },
                    label = { Text("+ " + featureLabel(f)) },
                )
            }
        }

        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Preview", style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
            OutlinedButton(onClick = {
                onThemeChanged(theme.copy(layouts = OverlayTheme.defaultLayout()))
            }) { Text("Reset positions") }
        }
        Spacer(Modifier.height(6.dp))
        var lastPressed by remember { mutableStateOf("") }
        Box(
            Modifier.fillMaxWidth().height(210.dp)
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.97f), RoundedCornerShape(16.dp)),
        ) {
            Text(
                "Game area preview",
                Modifier.align(Alignment.TopCenter).padding(top = 10.dp),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TouchOverlay(
                theme = theme,
                visibleFeatures = visibleFeatures,
                onButton = { feature, pressed ->
                    if (feature == OverlayFeature.JOYSTICK || feature == OverlayFeature.DPAD) {
                        if (!pressed) lastPressed = featureLabel(feature) + " released"
                    } else {
                        lastPressed = featureLabel(feature) + if (pressed) " pressed" else " released"
                    }
                },
                onJoystick = { dx, dy ->
                    lastPressed = "Direction: x=" + ((dx * 10).toInt() / 10f) + " y=" + ((dy * 10).toInt() / 10f)
                },
                onHotbarSlot = { slot -> lastPressed = "Hotbar slot " + slot + " selected" },
                onMove = { feature, dx, dy ->
                    val t = themeState.value
                    val cur = t.layouts.firstOrNull { it.feature == feature }
                        ?: ControlButtonLayout(feature)
                    val nx = (cur.offsetXFraction + dx).coerceIn(-1f, 1f)
                    val ny = (cur.offsetYFraction + dy).coerceIn(-1f, 1f)
                    onThemeState.value(t.withLayout(cur.copy(offsetXFraction = nx, offsetYFraction = ny)))
                },
            )
        }
        if (lastPressed.isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(lastPressed, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary)
        }
    }

    if (editorOpen) {
        ControlFullscreenEditor(
            theme = theme,
            visibleFeatures = visibleFeatures,
            onThemeChanged = onThemeChanged,
            onDismiss = { editorOpen = false },
        )
    }
}

/**
 * Editor kontrol layar penuh: tombol overlay digambar dalam ukuran asli di atas
 * seluruh layar (status/nav bar disembunyikan), sehingga geser posisi jauh lebih
 * presisi daripada pratinjau kecil. Tombol yang digeser otomatis terpilih dan
 * ukurannya bisa diatur lewat slider di bilah atas.
 */
@Composable
private fun ControlFullscreenEditor(
    theme: OverlayTheme,
    visibleFeatures: Set<OverlayFeature>,
    onThemeChanged: (OverlayTheme) -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = false,
        ),
    ) {
        val view = LocalView.current
        DisposableEffect(Unit) {
            val window = (view.parent as? DialogWindowProvider)?.window
            if (window != null) {
                window.setBackgroundDrawable(ColorDrawable(android.graphics.Color.BLACK))
                WindowCompat.setDecorFitsSystemWindows(window, false)
                val c = WindowCompat.getInsetsController(window, window.decorView)
                c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                c.hide(WindowInsetsCompat.Type.systemBars())
            }
            onDispose { }
        }
        var selected by remember { mutableStateOf<OverlayFeature?>(null) }
        val selLayout = selected?.let { f -> theme.layouts.firstOrNull { it.feature == f } }
        val editorThemeState = rememberUpdatedState(theme)
        val editorOnThemeState = rememberUpdatedState(onThemeChanged)
        Box(Modifier.fillMaxSize().background(Color(0xFF0B0F14))) {
            // Garis bantu 10% layar untuk perataan posisi.
            Canvas(Modifier.fillMaxSize()) {
                val grid = Color.White.copy(alpha = 0.08f)
                for (i in 1..9) {
                    val x = size.width * i / 10f
                    val y = size.height * i / 10f
                    drawLine(grid, Offset(x, 0f), Offset(x, size.height), 1f)
                    drawLine(grid, Offset(0f, y), Offset(size.width, y), 1f)
                }
                val mid = Color.White.copy(alpha = 0.16f)
                drawLine(mid, Offset(size.width / 2f, 0f), Offset(size.width / 2f, size.height), 2f)
                drawLine(mid, Offset(0f, size.height / 2f), Offset(size.width, size.height / 2f), 2f)
            }
            TouchOverlay(
                theme = theme,
                visibleFeatures = visibleFeatures,
                onButton = { _, _ -> },
                onMove = { feature, dx, dy ->
                    val t = editorThemeState.value
                    val cur = t.layouts.firstOrNull { it.feature == feature }
                        ?: ControlButtonLayout(feature)
                    val nx = (cur.offsetXFraction + dx).coerceIn(-1f, 1f)
                    val ny = (cur.offsetYFraction + dy).coerceIn(-1f, 1f)
                    editorOnThemeState.value(t.withLayout(cur.copy(offsetXFraction = nx, offsetYFraction = ny)))
                },
                selectedFeature = selected,
                onSelect = { selected = it },
                modifier = Modifier.fillMaxSize(),
            )
            Card(
                Modifier.align(Alignment.TopCenter).fillMaxWidth().padding(8.dp),
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = Color(0xF00B0F14)),
                border = BorderStroke(1.5.dp, theme.accent.copy(alpha = 0.7f)),
            ) {
                Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "Control Editor — Full Screen",
                            color = Color.White,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedButton(onClick = {
                            onThemeChanged(theme.copy(layouts = OverlayTheme.defaultLayout()))
                            selected = null
                        }) { Text("Reset Positions", color = Color.White) }
                        Spacer(Modifier.width(8.dp))
                        Button(onClick = onDismiss) { IconLabel(MinimalIconKind.CHECK, "Done", tint = MaterialTheme.colorScheme.onPrimary) }
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Drag buttons to move them. The selected button's size can be adjusted below.",
                        color = Color.White.copy(alpha = 0.8f),
                        style = MaterialTheme.typography.labelSmall,
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val label = selected?.let { featureLabel(it) } ?: "No button selected"
                        Text(
                            if (selLayout != null) "Selected: " + label + " (" + selLayout.sizeDp.toInt() + "dp)"
                            else label,
                            color = Color.White,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (selLayout != null) {
                            Spacer(Modifier.width(12.dp))
                            Text("Size", color = Color.White.copy(alpha = 0.8f),
                                style = MaterialTheme.typography.labelSmall)
                            Slider(
                                value = selLayout.sizeDp,
                                onValueChange = { v ->
                                    onThemeChanged(theme.withLayout(selLayout.copy(sizeDp = v)))
                                },
                                valueRange = 40f..150f,
                                modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                            )
                            Text(selLayout.sizeDp.toInt().toString() + "dp", color = Color.White,
                                style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
        }
    }
}

private fun featureLabel(f: OverlayFeature): String = when (f) {
    OverlayFeature.JOYSTICK -> "Joystick"
    OverlayFeature.DPAD -> "D-Pad"
    OverlayFeature.JUMP -> "Jump"
    OverlayFeature.SNEAK -> "Sneak"
    OverlayFeature.SPRINT -> "Sprint"
    OverlayFeature.ATTACK -> "Attack"
    OverlayFeature.INTERACT -> "Interact"
    OverlayFeature.CAMERA_GESTURE -> "Camera Gesture"
    OverlayFeature.INVENTORY -> "Inventory"
    OverlayFeature.CHAT -> "Chat (T)"
    OverlayFeature.DROP -> "Drop (Q)"
    OverlayFeature.PERSPECTIVE -> "Perspective (F5)"
    OverlayFeature.PAUSE -> "Pause (Esc)"
}
