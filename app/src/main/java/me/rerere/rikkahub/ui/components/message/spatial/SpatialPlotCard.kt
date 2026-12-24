package me.rerere.rikkahub.ui.components.message.spatial

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ChartScatter
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Fullscreen
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.spatial.SpatialLineColor
import me.rerere.rikkahub.data.ai.spatial.SpatialLineStyle
import me.rerere.rikkahub.data.ai.spatial.SpatialPlotSpec
import me.rerere.rikkahub.data.ai.spatial.SpatialPoint3
import me.rerere.rikkahub.data.ai.spatial.SurfaceMesh
import me.rerere.rikkahub.data.ai.spatial.format
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

private class SpatialCamera {
    var yaw by mutableFloatStateOf(-0.65f)
    var pitch by mutableFloatStateOf(0.58f)
    var zoom by mutableFloatStateOf(1f)
    var pan by mutableStateOf(Offset.Zero)

    fun reset() {
        yaw = -0.65f
        pitch = 0.58f
        zoom = 1f
        pan = Offset.Zero
    }
}

private class SpatialProjection(
    val size: Size,
    val spec: SpatialPlotSpec,
    yaw: Float,
    pitch: Float,
    zoom: Float,
    pan: Offset,
) {
    private val cosYaw = cos(yaw)
    private val sinYaw = sin(yaw)
    private val cosPitch = cos(pitch)
    private val sinPitch = sin(pitch)
    private val xMid = (spec.xMin + spec.xMax) / 2
    private val yMid = (spec.yMin + spec.yMax) / 2
    private val zMid = (spec.zMin + spec.zMax) / 2
    private val halfSpan = max(1e-9, spec.halfSpan)
    private val center = Offset(size.width / 2f + pan.x, size.height / 2f + pan.y)

    private fun unit(nx: Double, ny: Double, nz: Double): Offset {
        val rx = nx * cosYaw - ny * sinYaw
        val ry = nx * sinYaw + ny * cosYaw
        val screenY = ry * sinPitch + nz * cosPitch
        return Offset(rx.toFloat(), (-screenY).toFloat())
    }

    private fun fitScale(): Float {
        val dx = (spec.xMax - spec.xMin) / halfSpan
        val dy = (spec.yMax - spec.yMin) / halfSpan
        val dz = (spec.zMax - spec.zMin) / halfSpan
        val width = dx * abs(cosYaw) + dy * abs(sinYaw)
        val height = (dx * abs(sinYaw) + dy * abs(cosYaw)) * abs(sinPitch) + dz * abs(cosPitch)
        return min(
            size.width * 0.84f / max(0.01f, width.toFloat()),
            size.height * 0.84f / max(0.01f, height.toFloat()),
        )
    }

    private val scale = fitScale() * zoom

    fun project(x: Double, y: Double, z: Double): Offset {
        val nx = (x - xMid) / halfSpan
        val ny = (y - yMid) / halfSpan
        val nz = (z - zMid) / halfSpan
        return center + unit(nx, ny, nz) * scale
    }

    fun depth(x: Double, y: Double, z: Double): Float {
        val nx = (x - xMid) / halfSpan
        val ny = (y - yMid) / halfSpan
        val nz = (z - zMid) / halfSpan
        val ry = nx * sinYaw + ny * cosYaw
        // 屏幕右/上轴叉乘得到朝向观察者的方向：-ry*cosPitch + nz*sinPitch。
        // 值越大离观察者越近，排序后后画就能盖住远处的面
        return (-ry * cosPitch + nz * sinPitch).toFloat()
    }
}

private data class Quad(val points: List<Offset>, val depth: Float, val color: Color)

@Composable
fun SpatialPlotCard(
    spec: SpatialPlotSpec,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    val surfaceColors = spatialColors()
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 14.dp, top = 8.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = HugeIcons.ChartScatter,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = spec.title.ifBlank { stringResource(R.string.spatial_plot_title) },
                    modifier = Modifier.weight(1f).padding(start = 8.dp),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                )
                IconButton(onClick = { expanded = true }) {
                    Icon(HugeIcons.Fullscreen, stringResource(R.string.spatial_plot_expand))
                }
            }
            SpatialCanvas(
                spec = spec,
                surfaceColors = surfaceColors,
                modifier = Modifier.fillMaxWidth().aspectRatio(1.05f).padding(horizontal = 8.dp),
            )
            SurfaceLegend(spec, surfaceColors, modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp))
        }
    }
    if (expanded) {
        SpatialPlotDialog(spec = spec, onDismiss = { expanded = false })
    }
}

@Composable
private fun SpatialPlotDialog(
    spec: SpatialPlotSpec,
    onDismiss: () -> Unit,
) {
    val camera = remember { SpatialCamera() }
    val colors = spatialColors()
    Dialog(
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth().fillMaxSize(0.92f),
            shape = RoundedCornerShape(22.dp),
            color = MaterialTheme.colorScheme.surface,
        ) {
            Column {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = spec.title.ifBlank { stringResource(R.string.spatial_plot_title) },
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    IconButton(onClick = { camera.reset() }) {
                        Icon(HugeIcons.Refresh01, stringResource(R.string.spatial_plot_reset))
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(HugeIcons.Cancel01, stringResource(R.string.cancel))
                    }
                }
                SpatialCanvas(
                    spec = spec,
                    surfaceColors = colors,
                    camera = camera,
                    modifier = Modifier.fillMaxWidth().weight(1f).padding(12.dp),
                )
                Text(
                    text = stringResource(R.string.spatial_plot_hint),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun SpatialCanvas(
    spec: SpatialPlotSpec,
    surfaceColors: List<Color>,
    modifier: Modifier = Modifier,
    camera: SpatialCamera = remember { SpatialCamera() },
) {
    val meshes = remember(spec) { spec.sampleSurfaces(16) }
    val measurer = rememberTextMeasurer()
    val textColor = MaterialTheme.colorScheme.onSurfaceVariant
    val axisColor = MaterialTheme.colorScheme.outline
    val gridColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
    val pointColor = MaterialTheme.colorScheme.primary
    val errorColor = MaterialTheme.colorScheme.error

    Canvas(
        modifier = modifier
            .pointerInput(camera) { spatialGestures(camera) }
    ) {
        val projection = SpatialProjection(size, spec, camera.yaw, camera.pitch, camera.zoom, camera.pan)
        drawGrid(projection, gridColor)
        drawSurfaces(projection, meshes, surfaceColors)
        drawAxes(projection, axisColor, measurer, textColor)
        drawSegments(projection, spec)
        drawPoints(projection, spec, pointColor, measurer, textColor)
        if (spec.error != null) {
            val style = TextStyle(color = errorColor, fontSize = 12.sp)
            drawText(measurer, spec.error, topLeft = Offset(12f, 12f), style = style)
        }
    }
}

private suspend fun androidx.compose.ui.input.pointer.PointerInputScope.spatialGestures(camera: SpatialCamera) {
    awaitPointerEventScope {
        val down = awaitFirstDown(requireUnconsumed = false)
        var lastCentroid = down.position
        var lastDistance = 0f
        var lastPointerCount = 1
        while (true) {
            val event = awaitPointerEvent()
            val pressed = event.changes.filter { it.pressed }
            if (pressed.isEmpty()) break
            val centroid = pressed.fold(Offset.Zero) { acc, change -> acc + change.position } / pressed.size.toFloat()
            val distance = if (pressed.size >= 2) {
                (pressed[0].position - pressed[1].position).getDistance()
            } else 0f
            if (pressed.size != lastPointerCount) {
                // 手指数量变化（第二指按下/一指抬起）时只重置基准，不应用这次位移，避免画面跳一下
                lastPointerCount = pressed.size
                lastCentroid = centroid
                lastDistance = distance
            } else {
                if (pressed.size >= 2) {
                    if (lastDistance > 0f && distance > 0f) {
                        camera.zoom = (camera.zoom * (distance / lastDistance)).coerceIn(0.25f, 8f)
                    }
                    camera.pan += centroid - lastCentroid
                    lastDistance = distance
                } else {
                    camera.yaw += (centroid.x - lastCentroid.x) / 300f
                    camera.pitch = (camera.pitch + (centroid.y - lastCentroid.y) / 300f).coerceIn(-1.35f, 1.35f)
                }
                lastCentroid = centroid
            }
            event.changes.forEach { if (it.positionChanged()) it.consume() }
        }
    }
}

private fun DrawScope.drawGrid(projection: SpatialProjection, color: Color) {
    val spec = projection.spec
    val stepX = (spec.xMax - spec.xMin) / 8.0
    val stepY = (spec.yMax - spec.yMin) / 8.0
    for (i in 0..8) {
        val x = spec.xMin + stepX * i
        val a = projection.project(x, spec.yMin, spec.zMin)
        val b = projection.project(x, spec.yMax, spec.zMin)
        drawLine(color, a, b, strokeWidth = 1f)
    }
    for (i in 0..8) {
        val y = spec.yMin + stepY * i
        val a = projection.project(spec.xMin, y, spec.zMin)
        val b = projection.project(spec.xMax, y, spec.zMin)
        drawLine(color, a, b, strokeWidth = 1f)
    }
}

private fun DrawScope.drawSurfaces(
    projection: SpatialProjection,
    meshes: List<SurfaceMesh>,
    colors: List<Color>,
) {
    if (meshes.isEmpty()) return
    val quads = ArrayList<Quad>()
    meshes.forEach { mesh ->
        val stride = mesh.stride
        for (row in 0 until stride - 1) {
            for (col in 0 until stride - 1) {
                val a = mesh.vertices[row * stride + col] ?: continue
                val b = mesh.vertices[row * stride + col + 1] ?: continue
                val c = mesh.vertices[(row + 1) * stride + col + 1] ?: continue
                val d = mesh.vertices[(row + 1) * stride + col] ?: continue
                val pa = projection.project(a.x, a.y, a.z)
                val pb = projection.project(b.x, b.y, b.z)
                val pc = projection.project(c.x, c.y, c.z)
                val pd = projection.project(d.x, d.y, d.z)
                val depth = (projection.depth(a.x, a.y, a.z) + projection.depth(c.x, c.y, c.z)) / 2f
                quads += Quad(listOf(pa, pb, pc, pd), depth, colors[mesh.colorIndex % colors.size])
            }
        }
    }
    quads.sortBy { it.depth }
    quads.forEach { quad ->
        val path = Path().apply {
            moveTo(quad.points[0].x, quad.points[0].y)
            lineTo(quad.points[1].x, quad.points[1].y)
            lineTo(quad.points[2].x, quad.points[2].y)
            lineTo(quad.points[3].x, quad.points[3].y)
            close()
        }
        drawPath(path, quad.color)
    }
}

private fun DrawScope.drawAxes(
    projection: SpatialProjection,
    color: Color,
    measurer: TextMeasurer,
    textColor: Color,
) {
    val spec = projection.spec
    // 原点不在坐标范围内时（比如只看 x∈[2,5]），把轴平移到最近的边界，避免画到画布外
    val ox = when {
        spec.xMin <= 0.0 && spec.xMax >= 0.0 -> 0.0
        spec.xMin > 0.0 -> spec.xMin
        else -> spec.xMax
    }
    val oy = when {
        spec.yMin <= 0.0 && spec.yMax >= 0.0 -> 0.0
        spec.yMin > 0.0 -> spec.yMin
        else -> spec.yMax
    }
    val oz = when {
        spec.zMin <= 0.0 && spec.zMax >= 0.0 -> 0.0
        spec.zMin > 0.0 -> spec.zMin
        else -> spec.zMax
    }
    val xStart = projection.project(spec.xMin, oy, oz)
    val xEnd = projection.project(spec.xMax, oy, oz)
    val yStart = projection.project(ox, spec.yMin, oz)
    val yEnd = projection.project(ox, spec.yMax, oz)
    val zStart = projection.project(ox, oy, spec.zMin)
    val zEnd = projection.project(ox, oy, spec.zMax)
    drawLine(color, xStart, xEnd, strokeWidth = 2f)
    drawLine(color, yStart, yEnd, strokeWidth = 2f)
    drawLine(color, zStart, zEnd, strokeWidth = 2f)
    val style = TextStyle(color = textColor, fontSize = 11.sp)
    drawText(measurer, "x", topLeft = xEnd + Offset(4f, 2f), style = style)
    drawText(measurer, "y", topLeft = yEnd + Offset(4f, 2f), style = style)
    drawText(measurer, "z", topLeft = zEnd + Offset(4f, 2f), style = style)
}

private fun DrawScope.drawSegments(projection: SpatialProjection, spec: SpatialPlotSpec) {
    if (spec.segments.isEmpty()) return
    val byLabel = spec.points.associateBy { it.label.trim() }
    spec.segments.forEach { segment ->
        val from = byLabel[segment.from] ?: return@forEach
        val to = byLabel[segment.to] ?: return@forEach
        val a = projection.project(from.x, from.y, from.z)
        val b = projection.project(to.x, to.y, to.z)
        val effect = when (segment.style) {
            SpatialLineStyle.Solid -> null
            SpatialLineStyle.Dashed -> PathEffect.dashPathEffect(floatArrayOf(18f, 12f))
            SpatialLineStyle.Dotted -> PathEffect.dashPathEffect(floatArrayOf(3f, 8f))
            SpatialLineStyle.DashDot -> PathEffect.dashPathEffect(floatArrayOf(18f, 8f, 3f, 8f))
        }
        drawLine(
            color = segment.color.resolve(),
            start = a,
            end = b,
            strokeWidth = 5f,
            pathEffect = effect,
        )
    }
}

private fun DrawScope.drawPoints(
    projection: SpatialProjection,
    spec: SpatialPlotSpec,
    pointColor: Color,
    measurer: TextMeasurer,
    textColor: Color,
) {
    val style = TextStyle(color = textColor, fontSize = 11.sp)
    spec.points.forEach { point ->
        val p = projection.project(point.x, point.y, point.z)
        drawCircle(pointColor, radius = 4.5.dp.toPx(), center = p)
        val caption = point.caption
        if (caption.isNotBlank()) {
            drawText(measurer, caption, topLeft = p + Offset(6f, -18f), style = style)
        }
    }
}

private fun SpatialLineColor.resolve(): Color = when (this) {
    SpatialLineColor.Theme -> Color(0xFF6750A4)
    SpatialLineColor.Red -> Color(0xFFD32F2F)
    SpatialLineColor.Orange -> Color(0xFFF57C00)
    SpatialLineColor.Green -> Color(0xFF388E3C)
    SpatialLineColor.Teal -> Color(0xFF00796B)
    SpatialLineColor.Blue -> Color(0xFF1976D2)
    SpatialLineColor.Purple -> Color(0xFF7B1FA2)
    SpatialLineColor.Pink -> Color(0xFFC2185B)
    SpatialLineColor.Gray -> Color(0xFF757575)
    SpatialLineColor.Black -> Color(0xFF212121)
}

@Composable
private fun spatialColors(): List<Color> {
    val scheme = MaterialTheme.colorScheme
    return remember(scheme.primary, scheme.secondary, scheme.tertiary, scheme.error) {
        listOf(
            scheme.primary.copy(alpha = 0.42f),
            scheme.tertiary.copy(alpha = 0.42f),
            scheme.secondary.copy(alpha = 0.42f),
            scheme.error.copy(alpha = 0.35f),
            scheme.primaryContainer.copy(alpha = 0.55f),
            scheme.tertiaryContainer.copy(alpha = 0.55f),
        )
    }
}

@Composable
private fun SurfaceLegend(
    spec: SpatialPlotSpec,
    colors: List<Color>,
    modifier: Modifier = Modifier,
) {
    if (spec.surfaces.isEmpty() && spec.points.isEmpty()) return
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        spec.surfaces.distinctBy { it.colorIndex }.forEach { surface ->
            val color = colors[surface.colorIndex % colors.size]
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(width = 14.dp, height = 3.dp)
                        .background(color, RoundedCornerShape(2.dp))
                )
                Text(
                    text = surface.raw,
                    modifier = Modifier.padding(start = 6.dp),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
        if (spec.points.isNotEmpty()) {
            Text(
                text = spec.points.take(6).joinToString("  ") { it.caption },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
    }
}
