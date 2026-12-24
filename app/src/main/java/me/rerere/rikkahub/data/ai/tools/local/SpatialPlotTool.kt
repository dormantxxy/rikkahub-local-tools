package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.spatial.SpatialPlotSpec

private const val SPATIAL_PLOT_NAME = "plot_spatial"

internal fun buildSpatialPlotTool(): Tool = Tool(
    name = SPATIAL_PLOT_NAME,
    description = """
        Draw an interactive three-dimensional Cartesian coordinate system in the chat.
        Use surfaces z=f(x,y), labeled 3D points and straight segments between points for spatial
        functions, paraboloids, saddle surfaces, polyhedra, vectors and solid analytic geometry.
        The user can rotate with one finger and pan/zoom with two fingers.
        Use explicit x and y arguments in sin(x), cos(y), sqrt(x^2+y^2), etc.; never use other variables.
        Point labels are names only (A, B, P), without coordinates. For requested edges, define each
        endpoint as a point and add one segment {from:label,to:label} per edge. Close polygon outlines
        from the last vertex back to the first and omit unrequested diagonals.
        Choose ranges that include the useful surface and all important points.
        Use chart_display instead for ordinary 2D statistical charts.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("title", buildJsonObject {
                    put("type", "string")
                    put("description", "Short plain-text title in the user's language.")
                })
                put("surfaces", buildJsonObject {
                    put("type", "array")
                    put("description", "Up to 6 z=f(x,y) expressions. Supports + - * / % ^, parentheses, pi, e, x, y, sin, cos, tan, asin, acos, atan, sqrt, cbrt, abs, ln, log, exp, floor, ceil. A ± draws both branches.")
                    put("maxItems", SpatialPlotSpec.MAX_SURFACES)
                    put("items", buildJsonObject {
                        put("type", "string")
                        put("description", "Example: z = (x^2 + y^2) / 4 - 2")
                    })
                })
                put("points", buildJsonObject {
                    put("type", "array")
                    put("description", "Up to 64 labeled points in three dimensions.")
                    put("maxItems", SpatialPlotSpec.MAX_POINTS)
                    put("items", buildJsonObject {
                        put("type", "object")
                        put("properties", buildJsonObject {
                            put("x", numberSchema())
                            put("y", numberSchema())
                            put("z", numberSchema())
                            put("label", buildJsonObject {
                                put("type", "string")
                                put("description", "Point name only, e.g. A or P_1.")
                            })
                            put("show_coordinates", buildJsonObject {
                                put("type", "boolean")
                                put("description", "Show (x,y,z) next to the label. Defaults true.")
                            })
                        })
                        put("required", buildJsonArray { add("x"); add("y"); add("z") })
                    })
                })
                put("segments", buildJsonObject {
                    put("type", "array")
                    put("description", "Up to 32 straight edges joining two existing point labels.")
                    put("maxItems", SpatialPlotSpec.MAX_SEGMENTS)
                    put("items", buildJsonObject {
                        put("type", "object")
                        put("properties", buildJsonObject {
                            put("from", buildJsonObject { put("type", "string") })
                            put("to", buildJsonObject { put("type", "string") })
                            put("style", buildJsonObject {
                                put("type", "string")
                                put("enum", buildJsonArray {
                                    add("solid"); add("dashed"); add("dotted"); add("dash_dot")
                                })
                            })
                            put("color", buildJsonObject {
                                put("type", "string")
                                put("enum", buildJsonArray {
                                    add("default"); add("red"); add("orange"); add("green"); add("teal")
                                    add("blue"); add("purple"); add("pink"); add("gray"); add("black")
                                })
                            })
                        })
                        put("required", buildJsonArray { add("from"); add("to") })
                    })
                })
                for (axis in listOf("x", "y", "z")) {
                    put("${axis}_min", numberSchema())
                    put("${axis}_max", numberSchema())
                }
            }
        )
    },
    execute = { args: JsonObject ->
        val spec = SpatialPlotSpec.fromJson(args)
        val payload = if (spec == null) {
            buildJsonObject {
                put("error", "INVALID_SPATIAL_PLOT")
                put("message", "ranges must be valid and max must be greater than min")
            }
        } else {
            buildJsonObject {
                put("success", true)
                put("type", "spatial_plot")
                put("message", "The interactive 3D graph is now shown to the user in the chat.")
                spec.error?.let { put("warning", it) }
            }
        }
        listOf(UIMessagePart.Text(payload.toString()))
    }
)

private fun numberSchema(): JsonObject = buildJsonObject {
    put("type", "number")
    put("minimum", -1_000_000)
    put("maximum", 1_000_000)
}
