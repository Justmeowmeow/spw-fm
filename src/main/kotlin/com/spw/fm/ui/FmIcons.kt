package com.spw.fm.ui

import com.spw.fm.engine.*
import com.spw.fm.acoustic.*
import com.spw.fm.store.*
import com.spw.fm.host.*
import com.spw.fm.BuildInfo
import com.spw.fm.SaltFmPlugin

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

private val composePathFactory: (() -> Path)? by lazy {
    listOf(
        "androidx.compose.ui.graphics.SkiaBackedPath_skikoKt",
        "androidx.compose.ui.graphics.DesktopPath_desktopKt",
        "androidx.compose.ui.graphics.Path_nonAndroidKt"
    ).firstNotNullOfOrNull { clsName ->
        runCatching {
            val method = Class.forName(clsName).getMethod("Path")
            val factory: () -> Path = { method.invoke(null) as Path }
            factory
        }.getOrNull()
    }
}

/**
 * 安全构造 Compose [Path]：Compose 1.12+ 直接调用 `Path()` 会编译到宿主缺失的 `Path_nonAndroidKt`。
 */
internal fun newComposePath(): Path =
    composePathFactory?.invoke() ?: error("Compose Path factory unavailable")

/** 经典便携 FM 收音机图标（天线 + 机身 + 调谐旋钮 + 扬声器格栅）。 */
@Composable
internal fun FmRadioIcon(
    size: Dp = 20.dp,
    color: Color,
    strokeWidthFactor: Float = 1.85f / 24f,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(size)) {
        val sx = this.size.width / 24f
        val sy = this.size.height / 24f
        val stroke = Stroke(
            width = this.size.minDimension * strokeWidthFactor,
            cap = StrokeCap.Round,
            join = StrokeJoin.Round
        )
        drawLine(color, Offset(6f * sx, 9f * sy), Offset(17f * sx, 4f * sy), stroke.width, StrokeCap.Round)
        drawRoundRect(
            color = color,
            topLeft = Offset(3f * sx, 9f * sy),
            size = Size(18f * sx, 12f * sy),
            cornerRadius = CornerRadius(3f * sx, 3f * sy),
            style = stroke
        )
        drawCircle(
            color = color,
            radius = 2.2f * minOf(sx, sy),
            center = Offset(15.5f * sx, 15f * sy),
            style = stroke
        )
        drawLine(color, Offset(6.5f * sx, 13.5f * sy), Offset(10.5f * sx, 13.5f * sy), stroke.width, StrokeCap.Round)
        drawLine(color, Offset(6.5f * sx, 16.5f * sy), Offset(10.5f * sx, 16.5f * sy), stroke.width, StrokeCap.Round)
    }
}

@Composable
internal fun FmHeartIcon(
    filled: Boolean,
    size: Dp = 20.dp,
    color: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(size)) {
        val sx = this.size.width / 24f
        val sy = this.size.height / 24f
        val path = newComposePath().apply {
            moveTo(12f * sx, 6.1f * sy)
            cubicTo(10.6f * sx, 4.1f * sy, 8.7f * sx, 3.3f * sy, 6.9f * sx, 3.3f * sy)
            cubicTo(4.1f * sx, 3.3f * sy, 2.2f * sx, 5.5f * sy, 2.2f * sx, 8.5f * sy)
            cubicTo(2.2f * sx, 12.6f * sy, 6.6f * sx, 16.1f * sy, 11.4f * sx, 19.9f * sy)
            cubicTo(11.75f * sx, 20.2f * sy, 12.25f * sx, 20.2f * sy, 12.6f * sx, 19.9f * sy)
            cubicTo(17.4f * sx, 16.1f * sy, 21.8f * sx, 12.6f * sy, 21.8f * sx, 8.5f * sy)
            cubicTo(21.8f * sx, 5.5f * sy, 19.9f * sx, 3.3f * sy, 17.1f * sx, 3.3f * sy)
            cubicTo(15.3f * sx, 3.3f * sy, 13.4f * sx, 4.1f * sy, 12f * sx, 6.1f * sy)
            close()
        }
        drawPath(
            path = path,
            color = color,
            style = if (filled) Fill else Stroke(
                width = this.size.minDimension * (1.85f / 24f),
                cap = StrokeCap.Round,
                join = StrokeJoin.Round
            )
        )
    }
}

@Composable
internal fun FmPlayIcon(
    size: Dp = 22.dp,
    color: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(size)) {
        val sx = this.size.width / 24f
        val sy = this.size.height / 24f
        val path = newComposePath().apply {
            moveTo(6.5f * sx, 4.2f * sy)
            lineTo(19.8f * sx, 12f * sy)
            lineTo(6.5f * sx, 19.8f * sy)
            close()
        }
        drawPath(path = path, color = color, style = Fill)
    }
}

@Composable
internal fun FmPauseIcon(
    size: Dp = 22.dp,
    color: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(size)) {
        val sx = this.size.width / 24f
        val sy = this.size.height / 24f
        val radius = CornerRadius(1.2f * sx, 1.2f * sy)
        drawRoundRect(color, Offset(6f * sx, 4f * sy), Size(4f * sx, 16f * sy), radius)
        drawRoundRect(color, Offset(14f * sx, 4f * sy), Size(4f * sx, 16f * sy), radius)
    }
}

@Composable
internal fun FmSkipNextIcon(
    size: Dp = 20.dp,
    color: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(size)) {
        val sx = this.size.width / 24f
        val sy = this.size.height / 24f
        val sw = this.size.minDimension * (1.9f / 24f)
        val path = newComposePath().apply {
            moveTo(5f * sx, 4f * sy)
            lineTo(15f * sx, 12f * sy)
            lineTo(5f * sx, 20f * sy)
            close()
        }
        drawPath(path, color, style = Stroke(sw, cap = StrokeCap.Round, join = StrokeJoin.Round))
        drawLine(color, Offset(19f * sx, 5f * sy), Offset(19f * sx, 19f * sy), sw, StrokeCap.Round)
    }
}

@Composable
internal fun FmTrashIcon(
    size: Dp = 20.dp,
    color: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(size)) {
        val sx = this.size.width / 24f
        val sy = this.size.height / 24f
        val sw = this.size.minDimension * (1.9f / 24f)
        val stroke = Stroke(sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
        drawLine(color, Offset(3f * sx, 6f * sy), Offset(21f * sx, 6f * sy), sw, StrokeCap.Round)
        val body = newComposePath().apply {
            moveTo(19f * sx, 6f * sy)
            lineTo(18f * sx, 19.5f * sy)
            cubicTo(17.9f * sx, 20.5f * sy, 17.1f * sx, 21f * sy, 16f * sx, 21f * sy)
            lineTo(8f * sx, 21f * sy)
            cubicTo(6.9f * sx, 21f * sy, 6.1f * sx, 20.5f * sy, 6f * sx, 19.5f * sy)
            lineTo(5f * sx, 6f * sy)
        }
        drawPath(body, color, style = stroke)
        val handle = newComposePath().apply {
            moveTo(9f * sx, 6f * sy)
            lineTo(9f * sx, 4f * sy)
            cubicTo(9f * sx, 3.4f * sy, 9.4f * sx, 3f * sy, 10f * sx, 3f * sy)
            lineTo(14f * sx, 3f * sy)
            cubicTo(14.6f * sx, 3f * sy, 15f * sx, 3.4f * sy, 15f * sx, 4f * sy)
            lineTo(15f * sx, 6f * sy)
        }
        drawPath(handle, color, style = stroke)
        drawLine(color, Offset(10f * sx, 11f * sy), Offset(10f * sx, 16.5f * sy), sw, StrokeCap.Round)
        drawLine(color, Offset(14f * sx, 11f * sy), Offset(14f * sx, 16.5f * sy), sw, StrokeCap.Round)
    }
}

/** 饱满的音频波形图标（用于分类频道）。 */
@Composable
internal fun FmAudioWaveIcon(
    size: Dp = 20.dp,
    color: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(size)) {
        val sx = this.size.width / 24f
        val sy = this.size.height / 24f
        val sw = this.size.minDimension * (1.85f / 24f)
        drawLine(color, Offset(4f * sx, 10f * sy), Offset(4f * sx, 14f * sy), sw, StrokeCap.Round)
        drawLine(color, Offset(8f * sx, 6f * sy), Offset(8f * sx, 18f * sy), sw, StrokeCap.Round)
        drawLine(color, Offset(12f * sx, 8f * sy), Offset(12f * sx, 16f * sy), sw, StrokeCap.Round)
        drawLine(color, Offset(16f * sx, 5f * sy), Offset(16f * sx, 19f * sy), sw, StrokeCap.Round)
        drawLine(color, Offset(20f * sx, 10f * sy), Offset(20f * sx, 14f * sy), sw, StrokeCap.Round)
    }
}

@Composable
internal fun FmSettingsGearIcon(
    size: Dp = 20.dp,
    color: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(size)) {
        val cx = this.size.width / 2f
        val cy = this.size.height / 2f
        val unit = this.size.minDimension / 24f
        val sw = unit * 1.85f
        val stroke = Stroke(sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
        drawCircle(color, radius = 3.1f * unit, center = Offset(cx, cy), style = stroke)
        val innerR = 6.9f * unit
        val outerR = 9.4f * unit
        val toothPath = newComposePath()
        val teeth = 8
        for (i in 0 until teeth) {
            val base = (i * 2.0 * PI) / teeth
            val a1 = base - 0.24
            val a2 = base - 0.14
            val a3 = base + 0.14
            val a4 = base + 0.24
            val next = ((i + 1) * 2.0 * PI) / teeth - 0.24
            val p1 = Offset(cx + (innerR * cos(a1)).toFloat(), cy + (innerR * sin(a1)).toFloat())
            val p2 = Offset(cx + (outerR * cos(a2)).toFloat(), cy + (outerR * sin(a2)).toFloat())
            val p3 = Offset(cx + (outerR * cos(a3)).toFloat(), cy + (outerR * sin(a3)).toFloat())
            val p4 = Offset(cx + (innerR * cos(a4)).toFloat(), cy + (innerR * sin(a4)).toFloat())
            val pNext = Offset(cx + (innerR * cos(next)).toFloat(), cy + (innerR * sin(next)).toFloat())
            if (i == 0) toothPath.moveTo(p1.x, p1.y) else toothPath.lineTo(p1.x, p1.y)
            toothPath.lineTo(p2.x, p2.y)
            toothPath.lineTo(p3.x, p3.y)
            toothPath.lineTo(p4.x, p4.y)
            toothPath.lineTo(pNext.x, pNext.y)
        }
        toothPath.close()
        drawPath(toothPath, color, style = stroke)
    }
}

@Composable
internal fun FmCloseIcon(
    size: Dp = 18.dp,
    color: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(size)) {
        val sx = this.size.width / 24f
        val sy = this.size.height / 24f
        val sw = this.size.minDimension * (2f / 24f)
        drawLine(color, Offset(6f * sx, 6f * sy), Offset(18f * sx, 18f * sy), sw, StrokeCap.Round)
        drawLine(color, Offset(18f * sx, 6f * sy), Offset(6f * sx, 18f * sy), sw, StrokeCap.Round)
    }
}

@Composable
internal fun FmCheckIcon(
    size: Dp = 16.dp,
    color: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(size)) {
        val sx = this.size.width / 24f
        val sy = this.size.height / 24f
        val sw = this.size.minDimension * (2.2f / 24f)
        val path = newComposePath().apply {
            moveTo(5f * sx, 12.5f * sy)
            lineTo(10f * sx, 17.5f * sy)
            lineTo(19f * sx, 7f * sy)
        }
        drawPath(path, color, style = Stroke(sw, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

@Composable
internal fun FmChevronDownIcon(
    size: Dp = 14.dp,
    color: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(size)) {
        val sx = this.size.width / 24f
        val sy = this.size.height / 24f
        val sw = this.size.minDimension * (2.1f / 24f)
        val path = newComposePath().apply {
            moveTo(6f * sx, 9f * sy)
            lineTo(12f * sx, 15f * sy)
            lineTo(18f * sx, 9f * sy)
        }
        drawPath(path, color, style = Stroke(sw, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

/** 最近听过时钟回看图标。 */
@Composable
internal fun FmHistoryIcon(
    size: Dp = 18.dp,
    color: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(size)) {
        val sx = this.size.width / 24f
        val sy = this.size.height / 24f
        val sw = this.size.minDimension * (1.9f / 24f)
        drawArc(
            color = color,
            startAngle = -140f,
            sweepAngle = 290f,
            useCenter = false,
            topLeft = Offset(3.5f * sx, 3.5f * sy),
            size = Size(17f * sx, 17f * sy),
            style = Stroke(width = sw, cap = StrokeCap.Round)
        )
        val arrow = newComposePath().apply {
            moveTo(3.2f * sx, 5.2f * sy)
            lineTo(3.6f * sx, 9.6f * sy)
            lineTo(8.0f * sx, 9.0f * sy)
        }
        drawPath(arrow, color, style = Stroke(sw, cap = StrokeCap.Round, join = StrokeJoin.Round))
        drawLine(color, Offset(12f * sx, 7.6f * sy), Offset(12f * sx, 12.2f * sy), sw, StrokeCap.Round)
        drawLine(color, Offset(12f * sx, 12.2f * sy), Offset(15.4f * sx, 14.1f * sy), sw, StrokeCap.Round)
    }
}

/** 定时停播时钟图标。 */
@Composable
internal fun FmTimerIcon(
    size: Dp = 18.dp,
    color: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(size)) {
        val sx = this.size.width / 24f
        val sy = this.size.height / 24f
        val sw = this.size.minDimension * (1.9f / 24f)
        drawCircle(
            color = color,
            radius = 8f * minOf(sx, sy),
            center = Offset(12f * sx, 13f * sy),
            style = Stroke(width = sw)
        )
        drawLine(color, Offset(9f * sx, 2.8f * sy), Offset(15f * sx, 2.8f * sy), sw, StrokeCap.Round)
        drawLine(color, Offset(12f * sx, 2.8f * sy), Offset(12f * sx, 5f * sy), sw, StrokeCap.Round)
        drawLine(color, Offset(12f * sx, 9.2f * sy), Offset(12f * sx, 13.2f * sy), sw, StrokeCap.Round)
        drawLine(color, Offset(12f * sx, 13.2f * sy), Offset(15f * sx, 11.4f * sy), sw, StrokeCap.Round)
    }
}

/** 窄窗口频道列表入口图标。 */
@Composable
internal fun FmChannelsIcon(
    size: Dp = 16.dp,
    color: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(size)) {
        val sx = this.size.width / 24f
        val sy = this.size.height / 24f
        val sw = this.size.minDimension * (2f / 24f)
        drawLine(color, Offset(4f * sx, 7f * sy), Offset(20f * sx, 7f * sy), sw, StrokeCap.Round)
        drawLine(color, Offset(4f * sx, 12f * sy), Offset(16f * sx, 12f * sy), sw, StrokeCap.Round)
        drawLine(color, Offset(4f * sx, 17f * sy), Offset(12f * sx, 17f * sy), sw, StrokeCap.Round)
    }
}

/** 今天先不听图标（斜杠圆环）。 */
@Composable
internal fun FmSnoozeIcon(
    size: Dp = 14.dp,
    color: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(size)) {
        val sx = this.size.width / 24f
        val sy = this.size.height / 24f
        val sw = this.size.minDimension * (2f / 24f)
        drawCircle(
            color = color,
            radius = 8.2f * minOf(sx, sy),
            center = Offset(12f * sx, 12f * sy),
            style = Stroke(width = sw)
        )
        drawLine(color, Offset(6.5f * sx, 6.5f * sy), Offset(17.5f * sx, 17.5f * sy), sw, StrokeCap.Round)
    }
}

/** 最近入库星芒/新增图标（用于「最近入库」频道）。 */
@Composable
internal fun FmRecentAddedIcon(
    size: Dp = 20.dp,
    color: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(size)) {
        val sx = this.size.width / 24f
        val sy = this.size.height / 24f
        val sw = this.size.minDimension * (1.85f / 24f)
        val stroke = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val sparkle = newComposePath().apply {
            moveTo(12f * sx, 3f * sy)
            cubicTo(12.8f * sx, 8.2f * sy, 15.8f * sx, 11.2f * sy, 21f * sx, 12f * sy)
            cubicTo(15.8f * sx, 12.8f * sy, 12.8f * sx, 15.8f * sy, 12f * sx, 21f * sy)
            cubicTo(11.2f * sx, 15.8f * sy, 8.2f * sx, 12.8f * sy, 3f * sx, 12f * sy)
            cubicTo(8.2f * sx, 11.2f * sy, 11.2f * sx, 8.2f * sy, 12f * sx, 3f * sy)
            close()
        }
        drawPath(sparkle, color = color, style = stroke)
    }
}

/** 屏蔽列表搜索放大镜图标。 */
@Composable
internal fun FmSearchIcon(
    size: Dp = 14.dp,
    color: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(size)) {
        val sx = this.size.width / 24f
        val sy = this.size.height / 24f
        val sw = this.size.minDimension * (2f / 24f)
        drawCircle(
            color = color,
            radius = 6.2f * minOf(sx, sy),
            center = Offset(10.5f * sx, 10.5f * sy),
            style = Stroke(width = sw)
        )
        drawLine(color, Offset(15.2f * sx, 15.2f * sy), Offset(20f * sx, 20f * sy), sw, StrokeCap.Round)
    }
}
