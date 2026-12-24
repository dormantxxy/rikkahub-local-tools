package me.rerere.rikkahub.data.ai.spatial

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlin.math.max

data class SpatialVertex(val x: Double, val y: Double, val z: Double)

data class SpatialPoint3(
    val x: Double,
    val y: Double,
    val z: Double,
    val label: String = "",
    val showCoordinates: Boolean = true,
) {
    val caption: String
        get() = listOfNotNull(
            label.takeIf { it.isNotBlank() },
            if (showCoordinates) "(${format(x)}, ${format(y)}, ${format(z)})" else null,
        ).joinToString(" ")
}

enum class SpatialLineStyle { Solid, Dashed, Dotted, DashDot;
    companion object {
        fun parse(value: String?, dashed: Boolean): SpatialLineStyle = when (value?.lowercase()) {
            "dashed" -> Dashed
            "dotted" -> Dotted
            "dash_dot", "dashdot" -> DashDot
            "solid" -> Solid
            else -> if (dashed) Dashed else Solid
        }
    }
}

enum class SpatialLineColor { Theme, Red, Orange, Green, Teal, Blue, Purple, Pink, Gray, Black;
    companion object {
        fun parse(value: String?): SpatialLineColor = when (value?.lowercase()) {
            "red" -> Red
            "orange" -> Orange
            "green" -> Green
            "teal" -> Teal
            "blue" -> Blue
            "purple" -> Purple
            "pink" -> Pink
            "gray", "grey" -> Gray
            "black" -> Black
            else -> Theme
        }
    }
}

data class SpatialSegment3(
    val from: String,
    val to: String,
    val style: SpatialLineStyle = SpatialLineStyle.Solid,
    val color: SpatialLineColor = SpatialLineColor.Theme,
)

data class SpatialSurface(
    val raw: String,
    val expression: PlotExpression?,
    /** 同一表达式 ± 的两个分支共用一个颜色，图例按它去重 */
    val colorIndex: Int,
)

data class SurfaceMesh(
    val colorIndex: Int,
    val stride: Int,
    val vertices: List<SpatialVertex?>,
)

data class SpatialPlotSpec(
    val title: String,
    val xMin: Double,
    val xMax: Double,
    val yMin: Double,
    val yMax: Double,
    val zMin: Double,
    val zMax: Double,
    val surfaces: List<SpatialSurface>,
    val points: List<SpatialPoint3>,
    val segments: List<SpatialSegment3>,
    val error: String? = null,
) {
    val halfSpan: Double
        get() = max(xMax - xMin, max(yMax - yMin, zMax - zMin)) / 2.0

    fun sampleSurfaces(divisions: Int = 24): List<SurfaceMesh> {
        if (surfaces.isEmpty()) return emptyList()
        val stride = divisions + 1
        val result = mutableListOf<SurfaceMesh>()
        surfaces.forEach { surface ->
            val expression = surface.expression ?: return@forEach
            val vertices = ArrayList<SpatialVertex?>(stride * stride)
            for (row in 0..divisions) {
                val y = yMin + (yMax - yMin) * row / divisions
                for (col in 0..divisions) {
                    val x = xMin + (xMax - xMin) * col / divisions
                    val z = runCatching { expression.evaluate(x, y) }.getOrDefault(Double.NaN)
                    vertices += if (z.isFinite() && z >= zMin && z <= zMax) SpatialVertex(x, y, z) else null
                }
            }
            result += SurfaceMesh(surface.colorIndex, stride, vertices)
        }
        return result
    }

    companion object {
        const val MAX_SURFACES = 6
        /** ± 每个表达式最多两个分支 */
        private const val MAX_SURFACE_BRANCHES = MAX_SURFACES * 2
        const val MAX_POINTS = 64
        const val MAX_SEGMENTS = 32
        private const val MAX_COORDINATE = 1_000_000.0

        fun fromJson(element: JsonElement): SpatialPlotSpec? {
            val obj = element as? JsonObject ?: return null
            val xMin = obj.number("x_min") ?: -5.0
            val xMax = obj.number("x_max") ?: 5.0
            val yMin = obj.number("y_min") ?: -5.0
            val yMax = obj.number("y_max") ?: 5.0
            val zMin = obj.number("z_min") ?: -5.0
            val zMax = obj.number("z_max") ?: 5.0
            if (!(xMax > xMin && yMax > yMin && zMax > zMin)) return null

            val errors = mutableListOf<String>()
            val surfaces = mutableListOf<SpatialSurface>()
            var nextColor = 0
            (obj["surfaces"] as? JsonArray)?.take(MAX_SURFACES)?.forEach { item ->
                val raw = (item as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim().orEmpty()
                if (raw.isEmpty()) return@forEach
                // ± 拆成两个分支，但共用一个颜色/图例项；两个分支是同一曲面的上下半
                val branches = if ('±' in raw) listOf('+', '-') else listOf(null)
                val colorIndex = nextColor++
                branches.forEach { sign ->
                    if (surfaces.size >= MAX_SURFACE_BRANCHES) return@forEach
                    val text = if (sign == null) raw else raw.replace("±", sign.toString())
                    val compiled = runCatching { PlotExpression.compile(text) }
                    if (compiled.isSuccess) {
                        surfaces += SpatialSurface(raw, compiled.getOrNull(), colorIndex)
                    } else {
                        errors += compiled.exceptionOrNull()?.message.orEmpty()
                    }
                }
            }

            val points = mutableListOf<SpatialPoint3>()
            (obj["points"] as? JsonArray)?.take(MAX_POINTS)?.forEach { item ->
                val p = item as? JsonObject ?: return@forEach
                val x = p.number("x") ?: return@forEach
                val y = p.number("y") ?: return@forEach
                val z = p.number("z") ?: return@forEach
                if (listOf(x, y, z).any { !it.isFinite() || kotlin.math.abs(it) > MAX_COORDINATE }) return@forEach
                points += SpatialPoint3(
                    x = x,
                    y = y,
                    z = z,
                    label = p.string("label").orEmpty().take(40),
                    showCoordinates = (p["show_coordinates"] as? JsonPrimitive)?.booleanOrNull ?: true,
                )
            }

            val segments = mutableListOf<SpatialSegment3>()
            (obj["segments"] as? JsonArray)?.take(MAX_SEGMENTS)?.forEach { item ->
                val s = item as? JsonObject ?: return@forEach
                val from = s.string("from").orEmpty().trim()
                val to = s.string("to").orEmpty().trim()
                if (from.isEmpty() || to.isEmpty() || from == to) return@forEach
                segments += SpatialSegment3(
                    from = from,
                    to = to,
                    style = SpatialLineStyle.parse(s.string("style"), dashed = false),
                    color = SpatialLineColor.parse(s.string("color")),
                )
            }

            return SpatialPlotSpec(
                title = obj.string("title").orEmpty().take(100),
                xMin = xMin, xMax = xMax,
                yMin = yMin, yMax = yMax,
                zMin = zMin, zMax = zMax,
                surfaces = surfaces,
                points = points,
                segments = segments,
                error = errors.firstOrNull()?.takeIf { surfaces.isEmpty() && points.isEmpty() },
            )
        }
    }
}

private fun JsonObject.string(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

private fun JsonObject.number(key: String): Double? =
    (this[key] as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() }

internal fun format(value: Double): String {
    if (!value.isFinite()) return "—"
    val rounded = kotlin.math.round(value * 1000.0) / 1000.0
    return if (rounded == rounded.toLong().toDouble()) rounded.toLong().toString()
    else rounded.toString().trimEnd('0').trimEnd('.')
}
