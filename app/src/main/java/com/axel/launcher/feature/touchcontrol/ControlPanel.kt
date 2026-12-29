package com.axel.launcher.feature.touchcontrol

import android.graphics.drawable.ColorDrawable
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.util.UUID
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
    customButtons: List<CustomButton> = emptyList(),
    onCustomButtonsChanged: (List<CustomButton>) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val jumpSize = theme.layouts.firstOrNull { it.feature == OverlayFeature.JUMP }?.sizeDp ?: 72f
    val opacity = theme.layouts.firstOrNull { it.feature == OverlayFeature.JUMP }?.opacity ?: 1f
    var editorOpen by remember { mutableStateOf(false) }
    var buttonDialogOpen by remember { mutableStateOf(false) }
    var editingButton by remember { mutableStateOf<CustomButton?>(null) }
    val customButtonsState = rememberUpdatedState(customButtons)
    val onCustomButtonsState = rememberUpdatedState(onCustomButtonsChanged)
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
        mainFeatures.chunked(4).forEach { rowFeatures ->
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
        OverlayFeature.extraButtons.toList().chunked(4).forEach { rowFeatures ->
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                rowFeatures.forEach { f ->
                    val on = f in visibleFeatures
                    FilterChip(
                        selected = on,
                        onClick = { onFeaturesChanged(if (on) visibleFeatures - f else visibleFeatures + f) },
                        label = { Text("+ " + featureLabel(f)) },
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
        }

        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Custom buttons (keybind)", style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
            OutlinedButton(
                onClick = {
                    if (customButtons.size < MAX_CUSTOM_BUTTONS) {
                        editingButton = null
                        buttonDialogOpen = true
                    }
                },
                enabled = customButtons.size < MAX_CUSTOM_BUTTONS,
            ) { IconLabel(MinimalIconKind.PLUS, "Add button") }
        }
        if (customButtons.isEmpty()) {
            Text(
                "No custom buttons yet. Add a button, pick its keybind, then drag it to a comfortable spot.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            if (customButtons.size >= MAX_CUSTOM_BUTTONS) {
                Text(
                    "Maximum of " + MAX_CUSTOM_BUTTONS + " custom buttons reached.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Spacer(Modifier.height(4.dp))
            customButtons.forEach { btn ->
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 3.dp)
                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f), RoundedCornerShape(10.dp))
                        .padding(start = 10.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(btn.label, style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
                        Text("Key: " + btn.keyName, style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    TextButton(onClick = {
                        editingButton = btn
                        buttonDialogOpen = true
                    }) { Text("Edit") }
                    TextButton(onClick = {
                        onCustomButtonsChanged(customButtons.filterNot { it.id == btn.id })
                    }) { Text("Remove", color = MaterialTheme.colorScheme.error) }
                }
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
                customButtons = customButtons,
                onButton = { feature, pressed ->
                    if (feature == OverlayFeature.JOYSTICK || feature == OverlayFeature.DPAD) {
                        if (!pressed) lastPressed = featureLabel(feature) + " released"
                    } else {
                        lastPressed = featureLabel(feature) + if (pressed) " pressed" else " released"
                    }
                },
                onCustomButton = { btn, pressed ->
                    lastPressed = btn.label + " (" + btn.keyName + ")" +
                        if (pressed) " pressed" else " released"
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
                onCustomMove = { btn, dx, dy ->
                    val list = customButtonsState.value
                    val cur = list.firstOrNull { it.id == btn.id }
                    if (cur != null) {
                        val nx = (cur.offsetXFraction + dx).coerceIn(-1f, 1f)
                        val ny = (cur.offsetYFraction + dy).coerceIn(-1f, 1f)
                        onCustomButtonsState.value(
                            list.map {
                                if (it.id == cur.id) it.copy(offsetXFraction = nx, offsetYFraction = ny) else it
                            }
                        )
                    }
                },
            )
        }
        if (lastPressed.isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(lastPressed, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary)
        }
    }

    if (buttonDialogOpen) {
        CustomButtonDialog(
            initial = editingButton,
            nextIndex = customButtons.size,
            onDismiss = { buttonDialogOpen = false },
            onSave = { saved ->
                val exists = customButtons.any { it.id == saved.id }
                onCustomButtonsChanged(
                    if (exists) customButtons.map { if (it.id == saved.id) saved else it }
                    else customButtons + saved
                )
                buttonDialogOpen = false
            },
        )
    }

    if (editorOpen) {
        ControlFullscreenEditor(
            theme = theme,
            visibleFeatures = visibleFeatures,
            customButtons = customButtons,
            onThemeChanged = onThemeChanged,
            onFeaturesChanged = onFeaturesChanged,
            onCustomButtonsChanged = onCustomButtonsChanged,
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
    customButtons: List<CustomButton>,
    onThemeChanged: (OverlayTheme) -> Unit,
    onFeaturesChanged: (Set<OverlayFeature>) -> Unit,
    onCustomButtonsChanged: (List<CustomButton>) -> Unit,
    onDismiss: () -> Unit,
) {
    var selected by remember { mutableStateOf<OverlayFeature?>(null) }
    var selectedCustomId by remember { mutableStateOf<String?>(null) }
    var minimized by remember { mutableStateOf(false) }
    var addMenuOpen by remember { mutableStateOf(false) }
    var customDialogOpen by remember { mutableStateOf(false) }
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
        val selectedCustom = selectedCustomId?.let { id -> customButtons.firstOrNull { it.id == id } }
        val selLayout = selected?.let { f -> theme.layouts.firstOrNull { it.feature == f } }
        val editorThemeState = rememberUpdatedState(theme)
        val editorOnThemeState = rememberUpdatedState(onThemeChanged)
        val editorCustomState = rememberUpdatedState(customButtons)
        val editorOnCustomState = rememberUpdatedState(onCustomButtonsChanged)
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
                customButtons = customButtons,
                onButton = { _, _ -> },
                onCustomButton = { _, _ -> },
                onMove = { feature, dx, dy ->
                    val t = editorThemeState.value
                    val cur = t.layouts.firstOrNull { it.feature == feature }
                        ?: ControlButtonLayout(feature)
                    val nx = (cur.offsetXFraction + dx).coerceIn(-1f, 1f)
                    val ny = (cur.offsetYFraction + dy).coerceIn(-1f, 1f)
                    editorOnThemeState.value(t.withLayout(cur.copy(offsetXFraction = nx, offsetYFraction = ny)))
                },
                onCustomMove = { btn, dx, dy ->
                    val list = editorCustomState.value
                    val cur = list.firstOrNull { it.id == btn.id }
                    if (cur != null) {
                        val nx = (cur.offsetXFraction + dx).coerceIn(-1f, 1f)
                        val ny = (cur.offsetYFraction + dy).coerceIn(-1f, 1f)
                        editorOnCustomState.value(
                            list.map {
                                if (it.id == cur.id) it.copy(offsetXFraction = nx, offsetYFraction = ny) else it
                            }
                        )
                    }
                },
                selectedFeature = selected,
                selectedCustomId = selectedCustomId,
                onSelect = { f ->
                    selected = f
                    selectedCustomId = null
                },
                onSelectCustom = { btn ->
                    selectedCustomId = btn.id
                    selected = null
                },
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
                        OutlinedButton(onClick = { minimized = !minimized }) {
                            IconLabel(
                                if (minimized) MinimalIconKind.EXPAND else MinimalIconKind.CHEVRON_DOWN,
                                if (minimized) "Expand" else "Minimize",
                                tint = Color.White,
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        Button(onClick = onDismiss) { IconLabel(MinimalIconKind.CHECK, "Done", tint = MaterialTheme.colorScheme.onPrimary) }
                    }
                    if (!minimized) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "Drag buttons to move them. Tap Add button to show hidden buttons or add a custom keybind button. In game, hold a button and drag to rotate the camera while it stays pressed.",
                            color = Color.White.copy(alpha = 0.8f),
                            style = MaterialTheme.typography.labelSmall,
                        )
                        Spacer(Modifier.height(6.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            val label = selectedCustom?.label
                                ?: selected?.let { featureLabel(it) }
                                ?: "No button selected"
                            val selSize = selLayout?.sizeDp ?: selectedCustom?.sizeDp
                            Text(
                                if (selSize != null) "Selected: " + label + " (" + selSize.toInt() + "dp)"
                                else label,
                                color = Color.White,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            if (selSize != null) {
                                Spacer(Modifier.width(12.dp))
                                Text("Size", color = Color.White.copy(alpha = 0.8f),
                                    style = MaterialTheme.typography.labelSmall)
                                Slider(
                                    value = selSize,
                                    onValueChange = { v ->
                                        val l = selLayout
                                        val c = selectedCustom
                                        if (l != null) {
                                            onThemeChanged(theme.withLayout(l.copy(sizeDp = v)))
                                        } else if (c != null) {
                                            onCustomButtonsChanged(
                                                customButtons.map { if (it.id == c.id) it.copy(sizeDp = v) else it }
                                            )
                                        }
                                    },
                                    valueRange = 40f..150f,
                                    modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                                )
                                Text(selSize.toInt().toString() + "dp", color = Color.White,
                                    style = MaterialTheme.typography.labelSmall)
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            OutlinedButton(onClick = { addMenuOpen = !addMenuOpen }) {
                                IconLabel(
                                    MinimalIconKind.PLUS,
                                    if (addMenuOpen) "Close add menu" else "Add button",
                                    tint = Color.White,
                                )
                            }
                            OutlinedButton(onClick = {
                                onThemeChanged(theme.copy(layouts = OverlayTheme.defaultLayout()))
                                onCustomButtonsChanged(
                                    customButtons.mapIndexed { idx, b ->
                                        val (dx, dy) = defaultCustomPosition(idx)
                                        b.copy(offsetXFraction = dx, offsetYFraction = dy)
                                    }
                                )
                                selected = null
                                selectedCustomId = null
                            }) { Text("Reset Positions", color = Color.White) }
                        }
                        if (addMenuOpen) {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                "Show / hide buttons — tap to add or remove",
                                color = Color.White.copy(alpha = 0.85f),
                                style = MaterialTheme.typography.labelSmall,
                            )
                            Spacer(Modifier.height(4.dp))
                            LazyVerticalGrid(
                                columns = GridCells.Adaptive(minSize = 112.dp),
                                modifier = Modifier.fillMaxWidth().heightIn(max = 112.dp),
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                items(OverlayFeature.entries) { f ->
                                    val on = f in visibleFeatures
                                    FilterChip(
                                        selected = on,
                                        onClick = {
                                            onFeaturesChanged(if (on) visibleFeatures - f else visibleFeatures + f)
                                        },
                                        label = { Text(featureLabel(f), maxLines = 1) },
                                    )
                                }
                            }
                            Spacer(Modifier.height(4.dp))
                            Button(
                                onClick = {
                                    if (customButtons.size < MAX_CUSTOM_BUTTONS) customDialogOpen = true
                                },
                                enabled = customButtons.size < MAX_CUSTOM_BUTTONS,
                            ) { IconLabel(MinimalIconKind.PLUS, "Add custom keybind button") }
                        }
                    }
                }
            }
        }
    }
    if (customDialogOpen) {
        CustomButtonDialog(
            initial = null,
            nextIndex = customButtons.size,
            onDismiss = { customDialogOpen = false },
            onSave = { saved ->
                onCustomButtonsChanged(customButtons + saved)
                selectedCustomId = saved.id
                selected = null
                customDialogOpen = false
                addMenuOpen = false
            },
        )
    }
}


/** Dialog tambah/edit tombol kustom: label bebas + keybind (tangkap keyboard fisik atau pilih daftar). */
@Composable
private fun CustomButtonDialog(
    initial: CustomButton?,
    nextIndex: Int,
    onDismiss: () -> Unit,
    onSave: (CustomButton) -> Unit,
) {
    val start = remember(initial?.id) {
        initial ?: defaultCustomPosition(nextIndex).let { (dx, dy) ->
            CustomButton(
                id = "custom-" + UUID.randomUUID().toString().take(8),
                label = "",
                keyCode = 32,
                offsetXFraction = dx,
                offsetYFraction = dy,
            )
        }
    }
    var label by remember(start.id) { mutableStateOf(start.label) }
    var keyCode by remember(start.id) { mutableStateOf(start.keyCode) }
    var armed by remember(start.id) { mutableStateOf(false) }
    val focusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    LaunchedEffect(armed) {
        if (armed) runCatching { focusRequester.requestFocus() }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial != null) "Edit button" else "Add button with keybind") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(
                    value = label,
                    onValueChange = { label = it.take(10) },
                    label = { Text("Button label (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    "Keybind: " + KeyBindings.nameFor(keyCode),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary,
                )
                Spacer(Modifier.height(6.dp))
                Box(
                    Modifier.fillMaxWidth().height(46.dp)
                        .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(10.dp))
                        .focusRequester(focusRequester)
                        .onPreviewKeyEvent { ev ->
                            if (ev.type == KeyEventType.KeyDown) {
                                val mapped = KeyBindings.fromAndroidKeyCode(ev.nativeKeyEvent.keyCode)
                                if (mapped != null) {
                                    keyCode = mapped
                                    armed = false
                                    focusManager.clearFocus()
                                    true
                                } else false
                            } else false
                        }
                        .focusable()
                        .clickable { armed = true },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        if (armed) "Press a key on a physical keyboard…"
                        else "Tap here, then press a physical key",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    "Or pick a key:",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(4.dp))
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = 60.dp),
                    modifier = Modifier.fillMaxWidth().height(170.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    items(KeyBindings.presets) { choice ->
                        FilterChip(
                            selected = keyCode == choice.code,
                            onClick = { keyCode = choice.code },
                            label = {
                                Text(
                                    choice.name,
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1,
                                )
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val chosen = KeyBindings.nameFor(keyCode)
                    val finalLabel = label.trim().take(10).ifBlank { chosen }
                    onSave(start.copy(label = finalLabel, keyCode = keyCode))
                },
                enabled = keyCode > 0,
            ) { Text(if (initial != null) "Save" else "Add") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

private fun featureLabel(f: OverlayFeature): String = when (f) {
    OverlayFeature.JOYSTICK -> "Joystick"
    OverlayFeature.DPAD -> "D-Pad"
    OverlayFeature.JUMP -> "Jump"
    OverlayFeature.SNEAK -> "Sneak"
    OverlayFeature.SPRINT -> "Sprint"
    OverlayFeature.ATTACK -> "Attack (left click)"
    OverlayFeature.INTERACT -> "Interact (right click)"
    OverlayFeature.CAMERA_GESTURE -> "Camera Gesture"
    OverlayFeature.INVENTORY -> "Inventory"
    OverlayFeature.CHAT -> "Chat (T)"
    OverlayFeature.DROP -> "Drop (Q)"
    OverlayFeature.PERSPECTIVE -> "Perspective (F5)"
    OverlayFeature.PAUSE -> "Pause (Esc)"
    OverlayFeature.DEBUG -> "Debug (F3)"
    OverlayFeature.COMMAND -> "Command (/)"
    OverlayFeature.KEYBOARD -> "Keyboard"
}
