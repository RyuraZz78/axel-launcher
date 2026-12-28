package com.axel.launcher.feature.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Jenis ikon minimalis (digambar vektor, tanpa emoji). */
enum class MinimalIconKind {
    PLAY, PAUSE, STOP, PREV, NEXT, SEARCH, CLOSE, CHECK, PLUS, DOWNLOAD,
    USER, IMAGE, MUSIC, BACK, REFRESH, WARNING, LIGHTNING, PACKAGE, WRENCH,
    EXPAND, CHEVRON_DOWN, GEAR, LOGOUT, TRASH,
}

/** Ikon garis minimalis yang mengikuti warna teks (LocalContentColor). */
@Composable
fun MinimalIcon(
    kind: MinimalIconKind,
    modifier: Modifier = Modifier,
    tint: Color = LocalContentColor.current,
) {
    Canvas(modifier) {
        val s = size.minDimension
        val cx = size.width / 2f
        val cy = size.height / 2f
        val sw = s * 0.11f
        fun p(x: Float, y: Float) = Offset(cx + x * s, cy + y * s)
        fun line(x1: Float, y1: Float, x2: Float, y2: Float, w: Float = sw) {
            drawLine(tint, p(x1, y1), p(x2, y2), strokeWidth = w, cap = StrokeCap.Round)
        }
        fun fill(vararg pts: Float) {
            val path = Path().apply {
                var i = 0
                while (i + 1 < pts.size) {
                    val o = p(pts[i], pts[i + 1])
                    if (i == 0) moveTo(o.x, o.y) else lineTo(o.x, o.y)
                    i += 2
                }
                close()
            }
            drawPath(path, tint)
        }
        fun strokePath(vararg pts: Float, w: Float = sw, close: Boolean = false) {
            val path = Path().apply {
                var i = 0
                while (i + 1 < pts.size) {
                    val o = p(pts[i], pts[i + 1])
                    if (i == 0) moveTo(o.x, o.y) else lineTo(o.x, o.y)
                    i += 2
                }
                if (close) close()
            }
            drawPath(path, tint, style = Stroke(width = w, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
        when (kind) {
            MinimalIconKind.PLAY -> fill(-0.26f, -0.38f, 0.40f, 0f, -0.26f, 0.38f)
            MinimalIconKind.PAUSE -> {
                drawRoundRect(tint, p(-0.32f, -0.36f), Size(s * 0.22f, s * 0.72f), CornerRadius(s * 0.05f))
                drawRoundRect(tint, p(0.10f, -0.36f), Size(s * 0.22f, s * 0.72f), CornerRadius(s * 0.05f))
            }
            MinimalIconKind.STOP -> drawRoundRect(tint, p(-0.34f, -0.34f), Size(s * 0.68f, s * 0.68f), CornerRadius(s * 0.08f))
            MinimalIconKind.PREV -> {
                fill(-0.40f, -0.34f, -0.40f, 0.34f, 0.06f, 0f)
                drawRoundRect(tint, p(0.10f, -0.36f), Size(s * 0.14f, s * 0.72f), CornerRadius(s * 0.04f))
            }
            MinimalIconKind.NEXT -> {
                fill(0.40f, -0.34f, 0.40f, 0.34f, -0.06f, 0f)
                drawRoundRect(tint, p(-0.24f, -0.36f), Size(s * 0.14f, s * 0.72f), CornerRadius(s * 0.04f))
            }
            MinimalIconKind.SEARCH -> {
                drawCircle(tint, s * 0.26f, p(-0.08f, -0.08f), style = Stroke(sw))
                line(0.12f, 0.12f, 0.38f, 0.38f, sw)
            }
            MinimalIconKind.CLOSE -> { line(-0.34f, -0.34f, 0.34f, 0.34f); line(0.34f, -0.34f, -0.34f, 0.34f) }
            MinimalIconKind.CHECK -> strokePath(-0.38f, 0.04f, -0.10f, 0.32f, 0.40f, -0.32f)
            MinimalIconKind.PLUS -> { line(-0.34f, 0f, 0.34f, 0f); line(0f, -0.34f, 0f, 0.34f) }
            MinimalIconKind.DOWNLOAD -> {
                line(0f, -0.36f, 0f, 0.16f)
                strokePath(-0.24f, -0.04f, 0f, 0.18f, 0.24f, -0.04f)
                line(-0.34f, 0.38f, 0.34f, 0.38f)
            }
            MinimalIconKind.USER -> {
                drawCircle(tint, s * 0.19f, p(0f, -0.16f), style = Stroke(sw))
                drawArc(tint, 200f, 140f, false, p(-0.36f, 0.16f), Size(s * 0.72f, s * 0.62f), style = Stroke(sw, cap = StrokeCap.Round))
            }
            MinimalIconKind.IMAGE -> {
                drawRoundRect(tint, p(-0.40f, -0.32f), Size(s * 0.80f, s * 0.64f), CornerRadius(s * 0.10f), style = Stroke(sw))
                drawCircle(tint, s * 0.07f, p(-0.18f, -0.12f))
                strokePath(-0.30f, 0.22f, -0.06f, -0.04f, 0.10f, 0.10f, 0.20f, 0.02f, 0.34f, 0.20f)
            }
            MinimalIconKind.MUSIC -> {
                drawRoundRect(tint, p(-0.34f, 0.14f), Size(s * 0.22f, s * 0.18f), CornerRadius(s * 0.08f))
                drawRoundRect(tint, p(0.06f, 0.04f), Size(s * 0.22f, s * 0.18f), CornerRadius(s * 0.08f))
                line(-0.14f, 0.22f, -0.14f, -0.34f)
                line(0.26f, 0.12f, 0.26f, -0.40f)
                line(-0.14f, -0.34f, 0.26f, -0.40f, s * 0.14f)
            }
            MinimalIconKind.BACK -> {
                line(0.34f, 0f, -0.32f, 0f)
                strokePath(0.02f, -0.30f, -0.32f, 0f, 0.02f, 0.30f)
            }
            MinimalIconKind.REFRESH -> {
                drawArc(tint, -60f, 290f, false, p(-0.32f, -0.32f), Size(s * 0.64f, s * 0.64f), style = Stroke(sw, cap = StrokeCap.Round))
                fill(0.12f, -0.44f, 0.42f, -0.30f, 0.10f, -0.12f)
            }
            MinimalIconKind.WARNING -> {
                strokePath(0f, -0.36f, 0.38f, 0.32f, -0.38f, 0.32f, close = true)
                line(0f, -0.10f, 0f, 0.12f)
                drawCircle(tint, s * 0.055f, p(0f, 0.23f))
            }
            MinimalIconKind.LIGHTNING -> fill(0.08f, -0.44f, -0.28f, 0.04f, -0.02f, 0.04f, -0.10f, 0.44f, 0.30f, -0.08f, 0.02f, -0.08f)
            MinimalIconKind.PACKAGE -> {
                drawRoundRect(tint, p(-0.36f, -0.32f), Size(s * 0.72f, s * 0.64f), CornerRadius(s * 0.08f), style = Stroke(sw))
                line(-0.36f, -0.12f, 0.36f, -0.12f)
                line(0f, -0.32f, 0f, -0.12f)
            }
            MinimalIconKind.WRENCH -> {
                drawCircle(tint, s * 0.16f, p(-0.22f, -0.20f), style = Stroke(sw * 1.2f))
                line(-0.10f, -0.08f, 0.34f, 0.36f, sw * 1.3f)
            }
            MinimalIconKind.EXPAND -> {
                strokePath(-0.36f, -0.12f, -0.36f, -0.36f, -0.12f, -0.36f)
                strokePath(0.12f, -0.36f, 0.36f, -0.36f, 0.36f, -0.12f)
                strokePath(-0.36f, 0.12f, -0.36f, 0.36f, -0.12f, 0.36f)
                strokePath(0.12f, 0.36f, 0.36f, 0.36f, 0.36f, 0.12f)
            }
            MinimalIconKind.CHEVRON_DOWN -> strokePath(-0.32f, -0.14f, 0f, 0.18f, 0.32f, -0.14f)
            MinimalIconKind.GEAR -> {
                drawCircle(tint, s * 0.20f, p(0f, 0f), style = Stroke(sw))
                drawCircle(tint, s * 0.07f, p(0f, 0f))
                for (a in 0 until 8) {
                    val ang = a * 45.0 * Math.PI / 180.0
                    val c = kotlin.math.cos(ang).toFloat()
                    val sn = kotlin.math.sin(ang).toFloat()
                    line(0.26f * c, 0.26f * sn, 0.40f * c, 0.40f * sn, sw)
                }
            }
            MinimalIconKind.LOGOUT -> {
                strokePath(-0.06f, -0.34f, -0.36f, -0.34f, -0.36f, 0.34f, -0.06f, 0.34f)
                line(0.04f, 0f, 0.38f, 0f)
                strokePath(0.20f, -0.18f, 0.38f, 0f, 0.20f, 0.18f)
            }
            MinimalIconKind.TRASH -> {
                line(-0.34f, -0.26f, 0.34f, -0.26f)
                line(-0.12f, -0.26f, -0.12f, -0.38f)
                line(0.12f, -0.26f, 0.12f, -0.38f)
                line(-0.12f, -0.38f, 0.12f, -0.38f)
                strokePath(-0.24f, -0.26f, -0.20f, 0.36f, 0.20f, 0.36f, 0.24f, -0.26f)
            }
        }
    }
}

/** Ikon + teks sejajar (pengganti emoji di dalam tombol/label). */
@Composable
fun IconLabel(
    kind: MinimalIconKind,
    text: String,
    modifier: Modifier = Modifier,
    iconSize: Dp = 16.dp,
    tint: Color = LocalContentColor.current,
    style: TextStyle = MaterialTheme.typography.labelLarge,
    fontWeight: FontWeight? = null,
    maxLines: Int = 1,
) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
        MinimalIcon(kind, Modifier.size(iconSize), tint)
        Spacer(Modifier.width(6.dp))
        Text(text, style = style, fontWeight = fontWeight, color = tint, maxLines = maxLines)
    }
}
