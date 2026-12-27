package org.shipwrights.enderkinesis.client

import net.minecraft.client.Minecraft
import org.joml.Vector3d
import kotlin.math.sqrt

/** Vanilla silences a positional sound beyond 16 blocks, and sea events are far from the player. */
internal const val SEA_HEARD_DISTANCE = 8.0

/** Puts the point on the line from the listener toward (x, y, z), at most [SEA_HEARD_DISTANCE] away, into [out]. */
internal fun heardPoint(x: Double, y: Double, z: Double, out: Vector3d): Vector3d {
    val player = Minecraft.getInstance().player ?: return out.set(x, y, z)
    val ex = player.x
    val ey = player.eyeY
    val ez = player.z
    val dx = x - ex
    val dy = y - ey
    val dz = z - ez
    val d2 = dx * dx + dy * dy + dz * dz
    if (d2 <= SEA_HEARD_DISTANCE * SEA_HEARD_DISTANCE) return out.set(x, y, z)
    val k = SEA_HEARD_DISTANCE / sqrt(d2)
    return out.set(ex + dx * k, ey + dy * k, ez + dz * k)
}
