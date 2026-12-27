package org.shipwrights.enderkinesis.client.profile.bench

import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.tan
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec3

private const val BOX_CORNERS = 8
private const val MIN_DEPTH = 0.05

/**
 * Pixel rectangle (left, top, right, bottom; top row 0, as Screenshot.takeScreenshot gives it) of [box] seen from [eye]
 * with Minecraft's yaw and pitch in degrees (yaw 0 looks to +Z, positive pitch looks down) and a vertical FOV, or null
 * when a corner is behind the eye.
 */
internal fun projectBox(box: AABB, eye: Vec3, yawDeg: Float, pitchDeg: Float, fovDeg: Double, width: Int, height: Int): IntArray? {
    require(width > 0 && height > 0) { "screen size must be positive: ${width}x$height" }
    val yaw = Math.toRadians(yawDeg.toDouble())
    val pitch = Math.toRadians(pitchDeg.toDouble())
    val forward = Vec3(-sin(yaw) * cos(pitch), -sin(pitch), cos(yaw) * cos(pitch))
    val right = forward.cross(Vec3(0.0, 1.0, 0.0)).normalize()
    val up = right.cross(forward)
    val tanHalf = tan(Math.toRadians(fovDeg / 2.0))
    val aspect = width.toDouble() / height
    var left = Double.MAX_VALUE
    var top = Double.MAX_VALUE
    var rightPx = -Double.MAX_VALUE
    var bottom = -Double.MAX_VALUE
    for (corner in 0 until BOX_CORNERS) {
        val d = Vec3(
            if (corner and 1 == 0) box.minX else box.maxX,
            if (corner and 2 == 0) box.minY else box.maxY,
            if (corner and 4 == 0) box.minZ else box.maxZ,
        ).subtract(eye)
        val depth = d.dot(forward)
        if (depth < MIN_DEPTH) return null
        val x = (0.5 + d.dot(right) / (depth * tanHalf * aspect) / 2) * width
        val y = (0.5 - d.dot(up) / (depth * tanHalf) / 2) * height
        left = minOf(left, x)
        rightPx = maxOf(rightPx, x)
        top = minOf(top, y)
        bottom = maxOf(bottom, y)
    }
    return intArrayOf(floor(left).toInt(), floor(top).toInt(), ceil(rightPx).toInt(), ceil(bottom).toInt())
}
