/*
 * Animated thinking orbs, adapted for AndroidHarness 2 from the thinking-orb
 * feature in AndroidHarness Remastered (Kyrope01/AndroidHarness-Remastered),
 * which vendors Kraft (https://github.com/burkido/kraft), Copyright (c) 2026
 * Burak Karaduman, MIT License, itself a port of Libraries.dev
 * (https://github.com/Jakubantalik/Libraries.dev), Copyright (c) 2026 Jakub
 * Antalik, MIT License. See app/src/main/assets/licenses/thinking-orbs.txt.
 * This geometry is an original implementation of the same nine figures.
 */
package com.androidharness.app.ui.effects.orbs

import com.androidharness.app.data.ThinkingOrbStyle
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** One projected dot in unit space: x/y in [-1, 1], depth -1 (far) to 1 (near). */
internal data class OrbDot(val x: Double, val y: Double, val radius: Double, val depth: Double, val alpha: Double)

/** One projected line segment in unit space, with the nearer endpoint's depth. */
internal data class OrbLine(
    val x1: Double, val y1: Double, val x2: Double, val y2: Double,
    val depth: Double, val alpha: Double,
)

internal class OrbFrame(val dots: List<OrbDot>, val lines: List<OrbLine>)

private data class P3(val x: Double, val y: Double, val z: Double)

private fun rotate(p: P3, yaw: Double, pitch: Double): P3 {
    val cy = cos(yaw); val sy = sin(yaw)
    val x1 = p.x * cy + p.z * sy
    val z1 = -p.x * sy + p.z * cy
    val cp = cos(pitch); val sp = sin(pitch)
    return P3(x1, p.y * cp - z1 * sp, p.y * sp + z1 * cp)
}

private fun project(p: P3, baseRadius: Double): OrbDot {
    val scale = 1.0 / (1.0 + 0.28 * p.z)
    val depth = (-p.z).coerceIn(-1.0, 1.0)
    return OrbDot(
        x = p.x * scale, y = p.y * scale,
        radius = baseRadius * (0.55 + 0.45 * (depth + 1) / 2) * scale,
        depth = depth,
        alpha = 0.25 + 0.75 * (depth + 1) / 2,
    )
}

private fun frame(points: List<P3>, yaw: Double, pitch: Double, baseRadius: Double,
                  links: List<Pair<Int, Int>> = emptyList()): OrbFrame {
    val rotated = points.map { rotate(it, yaw, pitch) }
    val dots = rotated.map { project(it, baseRadius) }.sortedBy { it.depth }
    val lines = links.mapNotNull { (a, b) ->
        if (a !in rotated.indices || b !in rotated.indices) null else {
            val pa = project(rotated[a], baseRadius)
            val pb = project(rotated[b], baseRadius)
            OrbLine(pa.x, pa.y, pb.x, pb.y, maxOf(pa.depth, pb.depth),
                0.35 * minOf(pa.alpha, pb.alpha))
        }
    }.sortedBy { it.depth }
    return OrbFrame(dots, lines)
}

private fun spherePoint(lat: Double, lon: Double, r: Double): P3 =
    P3(r * cos(lat) * sin(lon), r * sin(lat), r * cos(lat) * cos(lon))

/**
 * The nine thinking figures at time [t] seconds. Pure math, no Compose, so the
 * shapes are unit-testable. [detail] scales point counts (small header icon
 * versus the larger settings preview).
 */
private val webLinks = mutableMapOf<Int, List<Pair<Int, Int>>>()

internal fun orbFrame(style: ThinkingOrbStyle, t: Double, detail: Double = 1.0): OrbFrame {
    val n = { base: Int -> maxOf(4, (base * detail).toInt()) }
    return when (style) {
        ThinkingOrbStyle.CLASSIC -> OrbFrame(emptyList(), emptyList())
        ThinkingOrbStyle.ORBITS -> {
            val pts = mutableListOf(P3(0.0, 0.0, 0.0))
            val tilts = listOf(0.0, PI / 3, -PI / 3)
            tilts.forEachIndexed { ring, tilt ->
                val count = n(26)
                for (i in 0 until count) {
                    val a = i.toDouble() / count * 2 * PI + t * (0.9 + ring * 0.25) * if (ring == 1) -1 else 1
                    val p = P3(cos(a) * 0.82, sin(a) * 0.82 * cos(tilt), sin(a) * 0.82 * sin(tilt))
                    pts += rotate(p, ring * 1.05, 0.0)
                }
            }
            frame(pts, t * 0.35, 0.45, 0.075)
        }
        ThinkingOrbStyle.GLOBE -> {
            val pts = mutableListOf<P3>()
            val lats = n(7); val lons = n(16)
            for (i in 0..lats) {
                val lat = -PI / 2 + PI * i / lats
                val ring = maxOf(1, (lons * cos(lat)).toInt())
                for (j in 0 until ring) pts += spherePoint(lat, j.toDouble() / ring * 2 * PI, 0.85)
            }
            frame(pts, t * 0.7, 0.35, 0.07)
        }
        ThinkingOrbStyle.RUBIK -> {
            val pts = mutableListOf<P3>()
            val twist = sin(t * 1.4) * 0.5
            for (x in -1..1) for (y in -1..1) for (z in -1..1) {
                var p = P3(x * 0.42, y * 0.42, z * 0.42)
                if (y == 1) p = rotate(p, twist, 0.0)
                if (x == -1) p = rotate(p, 0.0, twist * 0.7)
                pts += p
            }
            frame(pts, t * 0.55, 0.5, 0.11)
        }
        ThinkingOrbStyle.WAVE -> {
            val pts = mutableListOf<P3>()
            val side = n(9)
            for (i in 0 until side) for (j in 0 until side) {
                val x = -0.85 + 1.7 * i / (side - 1)
                val z = -0.85 + 1.7 * j / (side - 1)
                val y = 0.28 * sin(3.2 * x + t * 2.6) * cos(3.2 * z + t * 1.9)
                pts += P3(x, y, z)
            }
            frame(pts, t * 0.3, 0.85, 0.065)
        }
        ThinkingOrbStyle.WEB -> {
            val count = n(42)
            val pts = (0 until count).map { i ->
                val y = 1 - 2.0 * (i + 0.5) / count
                val r = sqrt(maxOf(0.0, 1 - y * y))
                val theta = i * 2.399963
                P3(cos(theta) * r * 0.85, y * 0.85, sin(theta) * r * 0.85)
            }
            // Node distances never change under rotation, so links are cached per count.
            val links = webLinks.getOrPut(count) {
                val out = mutableListOf<Pair<Int, Int>>()
                for (i in pts.indices) {
                    pts.indices.filter { it != i }
                        .sortedBy { j -> val d = pts[i]; val e = pts[j]
                            (d.x - e.x) * (d.x - e.x) + (d.y - e.y) * (d.y - e.y) + (d.z - e.z) * (d.z - e.z) }
                        .take(2)
                        .forEach { j -> if (i < j) out += i to j }
                }
                out.distinct()
            }
            frame(pts, t * 0.5, 0.4, 0.08, links)
        }
        ThinkingOrbStyle.BRAID -> {
            val pts = mutableListOf<P3>()
            val steps = n(40)
            for (strand in 0 until 3) {
                for (i in 0 until steps) {
                    val f = i.toDouble() / (steps - 1)
                    val a = f * 4 * PI + strand * 2 * PI / 3 + t * 2.2
                    pts += P3(cos(a) * 0.42, -0.9 + 1.8 * f, sin(a) * 0.42)
                }
            }
            frame(pts, t * 0.4, 0.15, 0.07)
        }
        ThinkingOrbStyle.RIBBON -> {
            val pts = mutableListOf<P3>()
            val steps = n(48); val lanes = 5
            for (i in 0 until steps) {
                val f = i.toDouble() / (steps - 1)
                val a = f * 2 * PI + t * 1.1
                val cx = cos(a) * 0.62; val cz = sin(a) * 0.62
                val cy = 0.38 * sin(2 * a + t * 1.7)
                val twist = a * 1.5 + t * 2.0
                for (lane in 0 until lanes) {
                    val w = -0.22 + 0.44 * lane / (lanes - 1)
                    pts += P3(cx + w * cos(twist) * cos(a), cy + w * sin(twist), cz + w * cos(twist) * sin(a))
                }
            }
            frame(pts, t * 0.45, 0.5, 0.062)
        }
        ThinkingOrbStyle.RING -> {
            val pts = mutableListOf<P3>()
            val breathe = 0.72 + 0.14 * sin(t * 2.0)
            val around = n(36); val tube = 6
            for (i in 0 until around) {
                val a = i.toDouble() / around * 2 * PI
                for (j in 0 until tube) {
                    val b = j.toDouble() / tube * 2 * PI + t * 1.6
                    val r = breathe + 0.16 * cos(b)
                    pts += P3(cos(a) * r, 0.16 * sin(b), sin(a) * r)
                }
            }
            frame(pts, t * 0.6, 0.9, 0.062)
        }
        ThinkingOrbStyle.MORPH -> {
            val pts = mutableListOf<P3>()
            val lats = n(8); val lons = n(18)
            for (i in 0..lats) {
                val lat = -PI / 2 + PI * i / lats
                val ring = maxOf(1, (lons * cos(lat)).toInt())
                for (j in 0 until ring) {
                    val lon = j.toDouble() / ring * 2 * PI
                    val wobble = 1 + 0.22 * sin(3 * lon + t * 2.4) * cos(2 * lat - t * 1.8) +
                        0.12 * sin(5 * lat + t * 3.1)
                    pts += spherePoint(lat, lon, 0.78 * wobble)
                }
            }
            frame(pts, t * 0.65, 0.4, 0.07)
        }
    }
}
