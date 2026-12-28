package com.axel.launcher.feature.touchcontrol

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlin.math.abs

/**
 * Overlay kontrol sentuh gaya Bedrock (joystick/area gerak besar di kiri,
 * tombol aksi berikon Sprint/Attack/Jump/Sneak/Interact, hotbar 1–9 di bawah).
 * Tampilan murni: event diteruskan lewat [onButton] (tekan/lepas tombol),
 * [onJoystick] (vektor gerak -1..1 untuk joystick/d-pad), dan [onHotbarSlot]
 * (slot 1–9). Pemetaan ke input game (LWJGL bridge) ada di feature/launch.
 *
 * Posisi tiap tombol memakai offsetXFraction/offsetYFraction (-1..1) dari
 * pusat layar (lihat [ControlButtonLayout]). Bila [onMove] tidak null, overlay
 * berada dalam mode editor: tombol langsung mengikuti jari saat digeser
 * (tanpa menunggu touch slop) dan menggambar posisinya secara real-time.
 */
@Composable
fun TouchOverlay(
    theme: OverlayTheme,
    visibleFeatures: Set<OverlayFeature>,
    onButton: (OverlayFeature, Boolean) -> Unit,
    modifier: Modifier = Modifier,
    onMove: ((OverlayFeature, Float, Float) -> Unit)? = null,
    /** Tombol yang sedang dipilih di editor (disorot). */
    selectedFeature: OverlayFeature? = null,
    /** Dipanggil saat pengguna mulai menekan/menggeser tombol (mode kustomisasi). */
    onSelect: ((OverlayFeature) -> Unit)? = null,
    /** Vektor gerak joystick/d-pad: x (-1 kiri..1 kanan), y (-1 atas..1 bawah). */
    onJoystick: ((Float, Float) -> Unit)? = null,
    /** Slot hotbar 1..9 ditekan. */
    onHotbarSlot: ((Int) -> Unit)? = null,
) {
    val shown = remember(theme.layouts, visibleFeatures) {
        theme.layouts.filter { it.feature in visibleFeatures }
    }
    val density = LocalDensity.current
    BoxWithConstraints(modifier.fillMaxSize()) {
        val maxW = maxWidth
        val maxH = maxHeight
        shown.forEach { layout ->
            if (layout.feature == OverlayFeature.HOTBAR) return@forEach
            val size = layout.size
            val availW = (maxW - size).coerceAtLeast(0.dp)
            val availH = (maxH - size).coerceAtLeast(0.dp)
            val fx = ((layout.offsetXFraction + 1f) / 2f).coerceIn(0f, 1f)
            val fy = ((layout.offsetYFraction + 1f) / 2f).coerceIn(0f, 1f)
            val x = availW * fx
            val y = availH * fy
            OverlayButton(
                theme = theme,
                layout = layout,
                modifier = Modifier.offset(x = x, y = y),
                dragMode = onMove != null,
                selected = selectedFeature == layout.feature,
                availWpx = with(density) { availW.toPx() },
                availHpx = with(density) { availH.toPx() },
                onPressed = { pressed -> onButton(layout.feature, pressed) },
                onVec = onJoystick,
                onDragStart = { onSelect?.invoke(layout.feature) },
                onDragDelta = { dx, dy -> onMove?.invoke(layout.feature, dx, dy) },
            )
        }
        // Hotbar akses cepat (slot 1-9) — menempel di bawah tengah, slot aktif putih.
        if (OverlayFeature.HOTBAR in visibleFeatures) {
            var selectedSlot by remember { mutableStateOf(1) }
            val hbLayout = theme.layoutFor(OverlayFeature.HOTBAR)
            val slotSize = (hbLayout.sizeDp * 0.82f).coerceIn(30f, 46f).dp
            Column(
                Modifier.align(Alignment.BottomCenter).padding(bottom = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (onMove != null) {
                    Text(
                        "Hotbar (posisi tetap di bawah) — ketuk untuk memilih slot",
                        style = MaterialTheme.typography.labelSmall,
                        color = theme.iconTint,
                    )
                    Spacer(Modifier.height(2.dp))
                }
                Row(
                    Modifier
                        .alpha(hbLayout.opacity)
                        .background(Color.Black.copy(alpha = 0.35f), RoundedCornerShape(12.dp))
                        .border(1.5.dp, theme.accent.copy(alpha = 0.55f), RoundedCornerShape(12.dp))
                        .padding(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    (1..9).forEach { slot ->
                        val activeSlot = slot == selectedSlot
                        Box(
                            Modifier.size(slotSize)
                                .clip(RoundedCornerShape(7.dp))
                                .background(
                                    if (activeSlot) Color.White.copy(alpha = 0.92f)
                                    else theme.container.copy(alpha = 0.75f)
                                )
                                .border(
                                    if (activeSlot) 2.5.dp else 1.5.dp,
                                    if (activeSlot) Color.White
                                    else theme.accent.copy(alpha = 0.6f),
                                    RoundedCornerShape(7.dp),
                                )
                                .pointerInput(slot) {
                                    detectTapGestures(onTap = {
                                        selectedSlot = slot
                                        onHotbarSlot?.invoke(slot)
                                    })
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                slot.toString(),
                                color = if (activeSlot) Color(0xFF111111) else theme.iconTint,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = if (activeSlot) FontWeight.Bold else FontWeight.Normal,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OverlayButton(
    theme: OverlayTheme,
    layout: ControlButtonLayout,
    modifier: Modifier,
    dragMode: Boolean,
    selected: Boolean,
    availWpx: Float,
    availHpx: Float,
    onPressed: (Boolean) -> Unit,
    onVec: ((Float, Float) -> Unit)?,
    onDragStart: () -> Unit,
    onDragDelta: (Float, Float) -> Unit,
) {
    var pressed by remember(layout.feature) { mutableStateOf(false) }
    var thumbX by remember(layout.feature) { mutableFloatStateOf(0f) }
    var thumbY by remember(layout.feature) { mutableFloatStateOf(0f) }

    // Callback terbaru selalu dipakai walau pointerInput tidak dibuat ulang.
    val currentOnPressed by rememberUpdatedState(onPressed)
    val currentOnVec by rememberUpdatedState(onVec)
    val currentOnDragStart by rememberUpdatedState(onDragStart)
    val currentOnDragDelta by rememberUpdatedState(onDragDelta)

    val feature = layout.feature
    val isJoystick = feature == OverlayFeature.JOYSTICK
    val isDpad = feature == OverlayFeature.DPAD
    val shape = RoundedCornerShape((theme.cornerRadiusDp.coerceAtLeast(8f)).dp)

    val interaction = if (dragMode) {
        // Editor: mulai geser SEGERA saat jari menyentuh (tanpa touch slop),
        // konsumsi event agar tidak direbut scroll, update posisi real-time.
        Modifier.pointerInput(feature, dragMode, availWpx, availHpx) {
            val halfW = (availWpx / 2f).coerceAtLeast(1f)
            val halfH = (availHpx / 2f).coerceAtLeast(1f)
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                down.consume()
                currentOnDragStart()
                var last = down.position
                while (true) {
                    val event = awaitPointerEvent()
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    if (!change.pressed) {
                        change.consume()
                        break
                    }
                    val delta = change.position - last
                    last = change.position
                    if (delta.x != 0f || delta.y != 0f) {
                        change.consume()
                        currentOnDragDelta(delta.x / halfW, delta.y / halfH)
                    }
                }
            }
        }
    } else if (isJoystick || isDpad) {
        // Joystick/d-pad: arah dihitung dari posisi jari relatif pusat tombol.
        Modifier.pointerInput(feature, dragMode) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                down.consume()
                val w = size.width.toFloat().coerceAtLeast(1f)
                val h = size.height.toFloat().coerceAtLeast(1f)
                fun normalize(p: Offset): Pair<Float, Float> {
                    val nx = ((p.x - w / 2f) / (w / 2f)).coerceIn(-1f, 1f)
                    val ny = ((p.y - h / 2f) / (h / 2f)).coerceIn(-1f, 1f)
                    return nx to ny
                }
                fun quantize(nx: Float, ny: Float): Pair<Float, Float> {
                    if (abs(nx) < 0.25f && abs(ny) < 0.25f) return 0f to 0f
                    return if (abs(nx) > abs(ny)) (if (nx < 0f) -1f else 1f) to 0f
                    else 0f to (if (ny < 0f) -1f else 1f)
                }
                pressed = true
                currentOnPressed(true)
                var vec = if (isDpad) quantize(down.position.x.let { (it - w / 2f) / (w / 2f) }, (down.position.y - h / 2f) / (h / 2f))
                else normalize(down.position)
                thumbX = if (isDpad) vec.first * 0.55f else vec.first
                thumbY = if (isDpad) vec.second * 0.55f else vec.second
                currentOnVec?.invoke(vec.first, vec.second)
                while (true) {
                    val event = awaitPointerEvent()
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    if (!change.pressed) {
                        change.consume()
                        break
                    }
                    change.consume()
                    val n = normalize(change.position)
                    vec = if (isDpad) quantize(n.first, n.second) else n
                    thumbX = if (isDpad) vec.first * 0.55f else vec.first
                    thumbY = if (isDpad) vec.second * 0.55f else vec.second
                    currentOnVec?.invoke(vec.first, vec.second)
                }
                pressed = false
                thumbX = 0f
                thumbY = 0f
                currentOnPressed(false)
                currentOnVec?.invoke(0f, 0f)
            }
        }
    } else {
        Modifier.pointerInput(feature, dragMode) {
            detectTapGestures(
                onPress = {
                    pressed = true
                    currentOnPressed(true)
                    try {
                        tryAwaitRelease()
                    } finally {
                        pressed = false
                        currentOnPressed(false)
                    }
                },
            )
        }
    }

    val highlighted = pressed || (dragMode && selected)
    val bg = when {
        highlighted -> theme.accent
        else -> theme.container
    }
    val fg = if (highlighted) theme.container else theme.iconTint
    val borderColor = theme.accent.copy(alpha = if (dragMode) 1f else 0.9f)

    Box(
        modifier
            .size(layout.size)
            .scale(if (pressed && !dragMode) 0.94f else 1f)
            .alpha(layout.opacity)
            .clip(shape)
            .background(bg)
            .border(
                when {
                    dragMode && selected -> 4.dp
                    dragMode -> 2.5.dp
                    pressed -> 3.dp
                    else -> 2.dp
                },
                borderColor,
                shape,
            )
            .then(interaction),
        contentAlignment = Alignment.Center,
    ) {
        when {
            isJoystick -> JoystickFace(theme, thumbX, thumbY, pressed, dragMode)
            isDpad -> DPadFace(theme, thumbX, thumbY, pressed, fg)
            else -> OverlayIcon(feature, fg, Modifier.fillMaxSize(0.58f))
        }
    }
}

/** Wajah joystick: kotak luar terang + knob kotak yang mengikuti jari. */
@Composable
private fun JoystickFace(theme: OverlayTheme, tx: Float, ty: Float, pressed: Boolean, dragMode: Boolean) {
    Canvas(Modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        val pad = w * 0.11f
        val thumb = w * 0.42f
        val maxOff = ((w - thumb) / 2f - pad).coerceAtLeast(0f)
        val cx = w / 2f + if (dragMode) 0f else tx * maxOff
        val cy = h / 2f + if (dragMode) 0f else ty * maxOff
        val topLeft = Offset(cx - thumb / 2f, cy - thumb / 2f)
        val radius = CornerRadius(w * 0.075f, w * 0.075f)
        // Bingkai dalam terang tipis agar mirip gaya tombol Bedrock.
        drawRoundRect(
            color = theme.iconTint.copy(alpha = 0.22f),
            topLeft = Offset(pad, pad),
            size = Size(w - pad * 2f, h - pad * 2f),
            cornerRadius = CornerRadius(w * 0.11f, w * 0.11f),
            style = Stroke(width = w * 0.025f),
        )
        // Knob tengah.
        drawRoundRect(
            color = if (pressed) theme.accent else theme.accent.copy(alpha = 0.55f),
            topLeft = topLeft,
            size = Size(thumb, thumb),
            cornerRadius = radius,
        )
        drawRoundRect(
            color = Color.Black.copy(alpha = 0.35f),
            topLeft = topLeft,
            size = Size(thumb, thumb),
            cornerRadius = radius,
            style = Stroke(width = w * 0.028f),
        )
    }
}

/** Wajah d-pad: empat panah arah; arah aktif disorot. */
@Composable
private fun DPadFace(theme: OverlayTheme, tx: Float, ty: Float, pressed: Boolean, fg: Color) {
    Canvas(Modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        val cx = w / 2f
        val cy = h / 2f
        val s = w * 0.20f
        val off = w * 0.28f
        fun tri(active: Boolean, x: Float, y: Float, dirX: Float, dirY: Float) {
            val color = if (active && pressed) theme.accent else fg.copy(alpha = if (active && pressed) 1f else 0.75f)
            val path = Path().apply {
                if (dirY < 0f) { // atas
                    moveTo(x, y - s * 0.75f); lineTo(x + s * 0.7f, y + s * 0.35f); lineTo(x - s * 0.7f, y + s * 0.35f)
                } else if (dirY > 0f) { // bawah
                    moveTo(x, y + s * 0.75f); lineTo(x + s * 0.7f, y - s * 0.35f); lineTo(x - s * 0.7f, y - s * 0.35f)
                } else if (dirX < 0f) { // kiri
                    moveTo(x - s * 0.75f, y); lineTo(x + s * 0.35f, y - s * 0.7f); lineTo(x + s * 0.35f, y + s * 0.7f)
                } else { // kanan
                    moveTo(x + s * 0.75f, y); lineTo(x - s * 0.35f, y - s * 0.7f); lineTo(x - s * 0.35f, y + s * 0.7f)
                }
                close()
            }
            drawPath(path, color)
        }
        tri(ty < -0.3f, cx, cy - off, 0f, -1f)
        tri(ty > 0.3f, cx, cy + off, 0f, 1f)
        tri(tx < -0.3f, cx - off, cy, -1f, 0f)
        tri(tx > 0.3f, cx + off, cy, 1f, 0f)
        val c = w * 0.12f
        drawRoundRect(
            color = fg.copy(alpha = 0.6f),
            topLeft = Offset(cx - c, cy - c),
            size = Size(c * 2f, c * 2f),
            cornerRadius = CornerRadius(w * 0.03f, w * 0.03f),
        )
    }
}

/** Ikon vektor tombol aksi (gaya piksel/sederhana, kontras dengan tema). */
@Composable
private fun OverlayIcon(feature: OverlayFeature, color: Color, modifier: Modifier) {
    when (feature) {
        OverlayFeature.CHAT, OverlayFeature.DROP, OverlayFeature.PAUSE, OverlayFeature.PERSPECTIVE -> {
            Text(
                textLabelFor(feature),
                color = color,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
            )
        }
        else -> Canvas(modifier) {
            val s = size.minDimension
            val cx = size.width / 2f
            val cy = size.height / 2f
            fun p(x: Float, y: Float) = Offset(cx + x * s, cy + y * s)
            fun line(x1: Float, y1: Float, x2: Float, y2: Float, width: Float = s * 0.11f) {
                drawLine(color, p(x1, y1), p(x2, y2), strokeWidth = width, cap = StrokeCap.Round)
            }
            fun poly(vararg pts: Float) {
                val path = Path().apply {
                    var idx = 0
                    while (idx + 1 < pts.size) {
                        val o = p(pts[idx], pts[idx + 1])
                        if (idx == 0) moveTo(o.x, o.y) else lineTo(o.x, o.y)
                        idx += 2
                    }
                    close()
                }
                drawPath(path, color)
            }
            when (feature) {
                OverlayFeature.SPRINT -> {
                    // Dua chevron ">>" (Sprint).
                    line(-0.36f, -0.30f, -0.08f, 0f)
                    line(-0.08f, 0f, -0.36f, 0.30f)
                    line(0.02f, -0.30f, 0.30f, 0f)
                    line(0.30f, 0f, 0.02f, 0.30f)
                }
                OverlayFeature.ATTACK -> {
                    // Pedang: bilah diagonal, pelindung, gagang, ujung.
                    poly(0.42f, -0.44f, 0.34f, -0.20f, 0.10f, 0.04f, -0.10f, -0.16f, 0.14f, -0.40f)
                    line(-0.22f, -0.10f, 0.02f, 0.14f, s * 0.10f)
                    line(-0.16f, 0.08f, -0.40f, 0.32f, s * 0.11f)
                    drawCircle(color, s * 0.065f, p(-0.42f, 0.34f))
                }
                OverlayFeature.JUMP -> {
                    // Panah atas + garis bawah.
                    poly(
                        0f, -0.44f, 0.34f, -0.08f, 0.14f, -0.08f, 0.14f, 0.20f,
                        -0.14f, 0.20f, -0.14f, -0.08f, -0.34f, -0.08f,
                    )
                    line(-0.36f, 0.40f, 0.36f, 0.40f, s * 0.10f)
                }
                OverlayFeature.SNEAK -> {
                    // Panah bawah + garis atas.
                    line(-0.36f, -0.40f, 0.36f, -0.40f, s * 0.10f)
                    poly(
                        0f, 0.44f, 0.34f, 0.08f, 0.14f, 0.08f, 0.14f, -0.20f,
                        -0.14f, -0.20f, -0.14f, 0.08f, -0.34f, 0.08f,
                    )
                }
                OverlayFeature.INTERACT -> {
                    // Bidikan: empat garis pendek mengarah ke tengah + titik pusat.
                    val w = s * 0.10f
                    line(-0.40f, 0f, -0.14f, 0f, w)
                    line(0.40f, 0f, 0.14f, 0f, w)
                    line(0f, -0.40f, 0f, -0.14f, w)
                    line(0f, 0.40f, 0f, 0.14f, w)
                    drawCircle(color, s * 0.09f, Offset(cx, cy))
                }
                OverlayFeature.FLY -> {
                    // Sayap/roket naik sederhana: panah atas dengan garis sayap.
                    poly(
                        0f, -0.42f, 0.28f, -0.10f, 0.10f, -0.10f, 0.10f, 0.26f,
                        -0.10f, 0.26f, -0.10f, -0.10f, -0.28f, -0.10f,
                    )
                    line(-0.40f, 0.14f, -0.22f, 0.36f, s * 0.09f)
                    line(0.40f, 0.14f, 0.22f, 0.36f, s * 0.09f)
                }
                OverlayFeature.INVENTORY -> {
                    // Peti: kotak + garis tutup + kait.
                    val r = s * 0.32f
                    drawRoundRect(
                        color = color,
                        topLeft = Offset(cx - r, cy - r * 0.85f),
                        size = Size(r * 2f, r * 1.7f),
                        cornerRadius = CornerRadius(s * 0.05f, s * 0.05f),
                        style = Stroke(width = s * 0.10f),
                    )
                    line(-r, -r * 0.22f, r, -r * 0.22f, s * 0.09f)
                    drawRoundRect(
                        color = color,
                        topLeft = Offset(cx - s * 0.07f, cy - r * 0.36f),
                        size = Size(s * 0.14f, s * 0.18f),
                        cornerRadius = CornerRadius(s * 0.02f, s * 0.02f),
                    )
                }
                OverlayFeature.CAMERA_GESTURE -> {
                    // Mata kamera.
                    val path = Path().apply {
                        moveTo(cx - s * 0.40f, cy)
                        quadraticBezierTo(cx, cy - s * 0.34f, cx + s * 0.40f, cy)
                        quadraticBezierTo(cx, cy + s * 0.34f, cx - s * 0.40f, cy)
                        close()
                    }
                    drawPath(path, color, style = Stroke(width = s * 0.09f))
                    drawCircle(color, s * 0.10f, Offset(cx, cy))
                }
                else -> {
                    drawCircle(color, s * 0.12f, Offset(cx, cy))
                }
            }
        }
    }
}

private fun textLabelFor(f: OverlayFeature): String = when (f) {
    OverlayFeature.CHAT -> "CHAT"
    OverlayFeature.DROP -> "DROP"
    OverlayFeature.PERSPECTIVE -> "F5"
    OverlayFeature.PAUSE -> "ESC"
    else -> ""
}

@Suppress("unused")
private fun labelFor(f: OverlayFeature): String = when (f) {
    OverlayFeature.JUMP -> "JUMP"; OverlayFeature.SNEAK -> "SNEAK"
    OverlayFeature.SPRINT -> "RUN"; OverlayFeature.FLY -> "FLY"
    OverlayFeature.ATTACK -> "ATK"; OverlayFeature.INTERACT -> "USE"
    OverlayFeature.JOYSTICK -> "STICK"; OverlayFeature.DPAD -> "PAD"
    OverlayFeature.INVENTORY -> "INV"; OverlayFeature.HOTBAR -> ""
    OverlayFeature.CAMERA_GESTURE -> "CAM"
    OverlayFeature.CHAT -> "CHAT"; OverlayFeature.DROP -> "DROP"
    OverlayFeature.PERSPECTIVE -> "F5"; OverlayFeature.PAUSE -> "ESC"
}
