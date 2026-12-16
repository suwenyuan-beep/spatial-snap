package com.yuha.picosharpqnn.ui

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

@Composable
fun PlusVectorIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val stroke = size.minDimension * 0.12f
        val pad = size.minDimension * 0.22f
        val cx = size.width * 0.5f
        val cy = size.height * 0.5f
        drawLine(color, Offset(cx, pad), Offset(cx, size.height - pad), strokeWidth = stroke, cap = StrokeCap.Round)
        drawLine(color, Offset(pad, cy), Offset(size.width - pad, cy), strokeWidth = stroke, cap = StrokeCap.Round)
    }
}

@Composable
fun TrashVectorIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val stroke = size.minDimension * 0.10f
        drawLine(color, Offset(w * 0.20f, h * 0.28f), Offset(w * 0.80f, h * 0.28f), strokeWidth = stroke, cap = StrokeCap.Round)
        drawLine(color, Offset(w * 0.38f, h * 0.18f), Offset(w * 0.62f, h * 0.18f), strokeWidth = stroke, cap = StrokeCap.Round)
        val body = Path().apply {
            moveTo(w * 0.27f, h * 0.30f)
            lineTo(w * 0.32f, h * 0.82f)
            lineTo(w * 0.68f, h * 0.82f)
            lineTo(w * 0.73f, h * 0.30f)
        }
        drawPath(body, color = color, style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
        drawLine(color, Offset(w * 0.43f, h * 0.44f), Offset(w * 0.44f, h * 0.70f), strokeWidth = stroke * 0.85f, cap = StrokeCap.Round)
        drawLine(color, Offset(w * 0.57f, h * 0.44f), Offset(w * 0.56f, h * 0.70f), strokeWidth = stroke * 0.85f, cap = StrokeCap.Round)
    }
}

@Composable
fun StarVectorIcon(filled: Boolean, color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val cx = size.width * 0.5f
        val cy = size.height * 0.52f
        val outerR = size.minDimension * 0.42f
        val innerR = outerR * 0.45f
        val path = Path()
        for (i in 0 until 10) {
            val angle = -PI / 2.0 + i * (PI / 5.0)
            val r = if (i % 2 == 0) outerR else innerR
            val x = cx + (r * cos(angle)).toFloat()
            val y = cy + (r * sin(angle)).toFloat()
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close()
        if (filled) {
            drawPath(path, color = color, style = Fill)
        } else {
            drawPath(path, color = color, style = Stroke(width = size.minDimension * 0.10f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}

@Composable
fun MoonVectorIcon(filled: Boolean, color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val path = Path().apply {
            moveTo(w * 0.62f, h * 0.16f)
            cubicTo(w * 0.34f, h * 0.18f, w * 0.20f, h * 0.48f, w * 0.36f, h * 0.72f)
            cubicTo(w * 0.48f, h * 0.88f, w * 0.72f, h * 0.86f, w * 0.82f, h * 0.72f)
            cubicTo(w * 0.64f, h * 0.74f, w * 0.48f, h * 0.60f, w * 0.50f, h * 0.42f)
            cubicTo(w * 0.50f, h * 0.30f, w * 0.55f, h * 0.22f, w * 0.62f, h * 0.16f)
            close()
        }
        drawPath(
            path,
            color = color,
            style = if (filled) Fill else Stroke(width = size.minDimension * 0.10f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        )
    }
}

@Composable
fun GridVectorIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val stroke = size.minDimension * 0.10f
        val boxSize = w * 0.28f
        val r = CornerRadius(w * 0.06f, w * 0.06f)
        drawRoundRect(color, topLeft = Offset(w * 0.16f, h * 0.16f), size = Size(boxSize, boxSize), cornerRadius = r, style = Stroke(stroke))
        drawRoundRect(color, topLeft = Offset(w * 0.56f, h * 0.16f), size = Size(boxSize, boxSize), cornerRadius = r, style = Stroke(stroke))
        drawRoundRect(color, topLeft = Offset(w * 0.16f, h * 0.56f), size = Size(boxSize, boxSize), cornerRadius = r, style = Stroke(stroke))
        drawRoundRect(color, topLeft = Offset(w * 0.56f, h * 0.56f), size = Size(boxSize, boxSize), cornerRadius = r, style = Stroke(stroke))
    }
}

@Composable
fun CloseVectorIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val stroke = size.minDimension * 0.12f
        val p = size.minDimension * 0.24f
        drawLine(color, Offset(p, p), Offset(size.width - p, size.height - p), strokeWidth = stroke, cap = StrokeCap.Round)
        drawLine(color, Offset(size.width - p, p), Offset(p, size.height - p), strokeWidth = stroke, cap = StrokeCap.Round)
    }
}

@Composable
fun ChevronVectorIcon(left: Boolean, color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val stroke = size.minDimension * 0.12f
        val path = Path().apply {
            if (left) {
                moveTo(w * 0.62f, h * 0.22f)
                lineTo(w * 0.34f, h * 0.50f)
                lineTo(w * 0.62f, h * 0.78f)
            } else {
                moveTo(w * 0.38f, h * 0.22f)
                lineTo(w * 0.66f, h * 0.50f)
                lineTo(w * 0.38f, h * 0.78f)
            }
        }
        drawPath(path, color = color, style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

@Composable
fun BackArrowVectorIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val stroke = size.minDimension * 0.11f
        val head = Path().apply {
            moveTo(w * 0.46f, h * 0.24f)
            lineTo(w * 0.20f, h * 0.50f)
            lineTo(w * 0.46f, h * 0.76f)
        }
        drawPath(head, color = color, style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
        drawLine(
            color = color,
            start = Offset(w * 0.24f, h * 0.50f),
            end = Offset(w * 0.80f, h * 0.50f),
            strokeWidth = stroke,
            cap = StrokeCap.Round
        )
    }
}

@Composable
fun CameraVectorIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val stroke = size.minDimension * 0.10f
        drawRoundRect(
            color = color,
            topLeft = Offset(w * 0.14f, h * 0.28f),
            size = Size(w * 0.72f, h * 0.52f),
            cornerRadius = CornerRadius(w * 0.12f, w * 0.12f),
            style = Stroke(width = stroke)
        )
        val topBump = Path().apply {
            moveTo(w * 0.34f, h * 0.28f)
            lineTo(w * 0.40f, h * 0.18f)
            lineTo(w * 0.60f, h * 0.18f)
            lineTo(w * 0.66f, h * 0.28f)
        }
        drawPath(topBump, color = color, style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
        drawCircle(
            color = color,
            radius = size.minDimension * 0.15f,
            center = Offset(w * 0.50f, h * 0.54f),
            style = Stroke(width = stroke)
        )
    }
}

@Composable
fun MicVectorIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val stroke = size.minDimension * 0.10f
        drawRoundRect(
            color = color,
            topLeft = Offset(w * 0.36f, h * 0.16f),
            size = Size(w * 0.28f, h * 0.44f),
            cornerRadius = CornerRadius(w * 0.14f, w * 0.14f),
            style = Stroke(stroke)
        )
        val arcPath = Path().apply {
            moveTo(w * 0.24f, h * 0.48f)
            cubicTo(w * 0.24f, h * 0.76f, w * 0.76f, h * 0.76f, w * 0.76f, h * 0.48f)
        }
        drawPath(arcPath, color = color, style = Stroke(width = stroke, cap = StrokeCap.Round))
        drawLine(color, Offset(w * 0.50f, h * 0.70f), Offset(w * 0.50f, h * 0.86f), strokeWidth = stroke, cap = StrokeCap.Round)
        drawLine(color, Offset(w * 0.36f, h * 0.86f), Offset(w * 0.64f, h * 0.86f), strokeWidth = stroke, cap = StrokeCap.Round)
    }
}

@Composable
fun SparkleFxVectorIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val cx = w * 0.46f
        val cy = h * 0.52f
        val r = size.minDimension * 0.34f
        val star = Path().apply {
            moveTo(cx, cy - r)
            quadraticTo(cx, cy, cx + r, cy)
            quadraticTo(cx, cy, cx, cy + r)
            quadraticTo(cx, cy, cx - r, cy)
            quadraticTo(cx, cy, cx, cy - r)
            close()
        }
        drawPath(star, color = color, style = Fill)
        drawCircle(color = color, radius = size.minDimension * 0.08f, center = Offset(w * 0.78f, h * 0.24f))
    }
}

@Composable
fun NotePencilVectorIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val stroke = size.minDimension * 0.10f
        drawRoundRect(
            color = color,
            topLeft = Offset(w * 0.18f, h * 0.20f),
            size = Size(w * 0.64f, h * 0.62f),
            cornerRadius = CornerRadius(w * 0.12f, w * 0.12f),
            style = Stroke(stroke)
        )
        drawLine(color, Offset(w * 0.32f, h * 0.40f), Offset(w * 0.68f, h * 0.40f), strokeWidth = stroke, cap = StrokeCap.Round)
        drawLine(color, Offset(w * 0.32f, h * 0.58f), Offset(w * 0.56f, h * 0.58f), strokeWidth = stroke, cap = StrokeCap.Round)
    }
}

@Composable
fun PlayPauseVectorIcon(isPlaying: Boolean, color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        if (isPlaying) {
            val barW = w * 0.16f
            drawRoundRect(color, Offset(w * 0.28f, h * 0.24f), Size(barW, h * 0.52f), CornerRadius(barW / 2, barW / 2))
            drawRoundRect(color, Offset(w * 0.56f, h * 0.24f), Size(barW, h * 0.52f), CornerRadius(barW / 2, barW / 2))
        } else {
            val tri = Path().apply {
                moveTo(w * 0.32f, h * 0.22f)
                lineTo(w * 0.76f, h * 0.50f)
                lineTo(w * 0.32f, h * 0.78f)
                close()
            }
            drawPath(tri, color = color, style = Fill)
        }
    }
}

@Composable
fun BoltVectorIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val p = Path().apply {
            moveTo(w * 0.56f, h * 0.12f)
            lineTo(w * 0.26f, h * 0.54f)
            lineTo(w * 0.50f, h * 0.54f)
            lineTo(w * 0.44f, h * 0.88f)
            lineTo(w * 0.76f, h * 0.44f)
            lineTo(w * 0.52f, h * 0.44f)
            close()
        }
        drawPath(p, color = color, style = Fill)
    }
}

@Composable
fun ResetPoseVectorIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val stroke = size.minDimension * 0.11f
        val pad = size.minDimension * 0.18f
        drawArc(
            color = color,
            startAngle = -140f,
            sweepAngle = -275f,
            useCenter = false,
            topLeft = Offset(pad, pad),
            size = Size(w - pad * 2f, h - pad * 2f),
            style = Stroke(width = stroke, cap = StrokeCap.Round)
        )
        // Arrowhead pointing counter-clockwise at top-left of the arc
        val tip = Offset(w * 0.23f, h * 0.29f)
        val arrow = Path().apply {
            moveTo(tip.x, tip.y)
            lineTo(tip.x + w * 0.18f, tip.y - h * 0.06f)
            lineTo(tip.x + w * 0.03f, tip.y - h * 0.20f)
            close()
        }
        drawPath(arrow, color = color, style = Fill)
    }
}

@Composable
fun AlbumBookVectorIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val stroke = size.minDimension * 0.10f
        drawRoundRect(
            color = color,
            topLeft = Offset(w * 0.18f, h * 0.16f),
            size = Size(w * 0.64f, h * 0.68f),
            cornerRadius = CornerRadius(w * 0.10f, w * 0.10f),
            style = Stroke(stroke)
        )
        drawLine(color, Offset(w * 0.34f, h * 0.18f), Offset(w * 0.34f, h * 0.82f), strokeWidth = stroke, cap = StrokeCap.Round)
        drawCircle(color = color, radius = size.minDimension * 0.08f, center = Offset(w * 0.58f, h * 0.44f))
    }
}

@Composable
fun HeadsetVectorIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val stroke = size.minDimension * 0.10f
        drawRoundRect(
            color = color,
            topLeft = Offset(w * 0.14f, h * 0.28f),
            size = Size(w * 0.72f, h * 0.44f),
            cornerRadius = CornerRadius(w * 0.16f, w * 0.16f),
            style = Stroke(stroke)
        )
        val bridge = Path().apply {
            moveTo(w * 0.36f, h * 0.72f)
            cubicTo(w * 0.44f, h * 0.56f, w * 0.56f, h * 0.56f, w * 0.64f, h * 0.72f)
        }
        drawPath(bridge, color = color, style = Stroke(width = stroke, cap = StrokeCap.Round))
    }
}

@Composable
fun PhoneVectorIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val stroke = size.minDimension * 0.10f
        drawRoundRect(
            color = color,
            topLeft = Offset(w * 0.28f, h * 0.14f),
            size = Size(w * 0.44f, h * 0.72f),
            cornerRadius = CornerRadius(w * 0.10f, w * 0.10f),
            style = Stroke(stroke)
        )
        drawLine(color, Offset(w * 0.42f, h * 0.74f), Offset(w * 0.58f, h * 0.74f), strokeWidth = stroke, cap = StrokeCap.Round)
    }
}

@Composable
fun SettingsGearVectorIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val cx = size.width * 0.5f
        val cy = size.height * 0.5f
        val stroke = size.minDimension * 0.10f
        val rInner = size.minDimension * 0.16f
        val rOuter = size.minDimension * 0.31f
        val rTip = size.minDimension * 0.40f
        drawCircle(color = color, radius = rInner, center = Offset(cx, cy), style = Stroke(stroke))
        drawCircle(color = color, radius = rOuter, center = Offset(cx, cy), style = Stroke(stroke))
        for (i in 0 until 8) {
            val ang = i * (PI / 4.0)
            val sx = cx + (rOuter * cos(ang)).toFloat()
            val sy = cy + (rOuter * sin(ang)).toFloat()
            val ex = cx + (rTip * cos(ang)).toFloat()
            val ey = cy + (rTip * sin(ang)).toFloat()
            drawLine(color, Offset(sx, sy), Offset(ex, ey), strokeWidth = stroke * 1.15f, cap = StrokeCap.Round)
        }
    }
}

@Composable
fun SortVectorIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val stroke = size.minDimension * 0.11f
        drawLine(color, Offset(w * 0.16f, h * 0.26f), Offset(w * 0.84f, h * 0.26f), strokeWidth = stroke, cap = StrokeCap.Round)
        drawLine(color, Offset(w * 0.24f, h * 0.50f), Offset(w * 0.76f, h * 0.50f), strokeWidth = stroke, cap = StrokeCap.Round)
        drawLine(color, Offset(w * 0.34f, h * 0.74f), Offset(w * 0.66f, h * 0.74f), strokeWidth = stroke, cap = StrokeCap.Round)
    }
}

@Composable
fun Cube3DVectorIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val stroke = size.minDimension * 0.10f
        val cx = w * 0.50f
        val cy = h * 0.50f
        val r = size.minDimension * 0.36f
        val dx = r * 0.866f
        val dy = r * 0.50f
        val hex = Path().apply {
            moveTo(cx, cy - r)
            lineTo(cx + dx, cy - dy)
            lineTo(cx + dx, cy + dy)
            lineTo(cx, cy + r)
            lineTo(cx - dx, cy + dy)
            lineTo(cx - dx, cy - dy)
            close()
        }
        drawPath(hex, color = color, style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
        drawLine(color, Offset(cx, cy), Offset(cx, cy + r), strokeWidth = stroke, cap = StrokeCap.Round)
        drawLine(color, Offset(cx, cy), Offset(cx - dx, cy - dy), strokeWidth = stroke, cap = StrokeCap.Round)
        drawLine(color, Offset(cx, cy), Offset(cx + dx, cy - dy), strokeWidth = stroke, cap = StrokeCap.Round)
    }
}

@Composable
fun MinimizeVectorIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val stroke = size.minDimension * 0.12f
        drawLine(color, Offset(w * 0.22f, h * 0.68f), Offset(w * 0.78f, h * 0.68f), strokeWidth = stroke, cap = StrokeCap.Round)
        val chev = Path().apply {
            moveTo(w * 0.30f, h * 0.32f)
            lineTo(w * 0.50f, h * 0.50f)
            lineTo(w * 0.70f, h * 0.32f)
        }
        drawPath(chev, color = color, style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

@Composable
fun ExpandVectorIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val stroke = size.minDimension * 0.12f
        drawLine(color, Offset(w * 0.22f, h * 0.72f), Offset(w * 0.78f, h * 0.72f), strokeWidth = stroke, cap = StrokeCap.Round)
        val chev = Path().apply {
            moveTo(w * 0.30f, h * 0.50f)
            lineTo(w * 0.50f, h * 0.32f)
            lineTo(w * 0.70f, h * 0.50f)
        }
        drawPath(chev, color = color, style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

@Composable
fun FolderAddVectorIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val stroke = size.minDimension * 0.10f
        val folder = Path().apply {
            moveTo(w * 0.16f, h * 0.28f)
            lineTo(w * 0.42f, h * 0.28f)
            lineTo(w * 0.50f, h * 0.38f)
            lineTo(w * 0.84f, h * 0.38f)
            lineTo(w * 0.84f, h * 0.78f)
            lineTo(w * 0.16f, h * 0.78f)
            close()
        }
        drawPath(folder, color = color, style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
        drawLine(color, Offset(w * 0.50f, h * 0.48f), Offset(w * 0.50f, h * 0.68f), strokeWidth = stroke * 0.9f, cap = StrokeCap.Round)
        drawLine(color, Offset(w * 0.40f, h * 0.58f), Offset(w * 0.60f, h * 0.58f), strokeWidth = stroke * 0.9f, cap = StrokeCap.Round)
    }
}

@Composable
fun VerticalChevronVectorIcon(up: Boolean, color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val stroke = size.minDimension * 0.14f
        val topY = if (up) h * 0.34f else h * 0.66f
        val baseY = if (up) h * 0.66f else h * 0.34f
        val path = Path().apply {
            moveTo(w * 0.22f, baseY)
            lineTo(w * 0.50f, topY)
            lineTo(w * 0.78f, baseY)
        }
        drawPath(path, color = color, style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}
