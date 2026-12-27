package org.shipwrights.enderkinesis.client

import net.minecraft.client.model.geom.ModelPart
import org.joml.Matrix4f
import org.joml.Vector3f

/** The hood tip is solid: it stops at the back, and does not go into it. */
internal class HoodStop {

    private val toBody = Matrix4f()
    private val tip = Matrix4f()
    private val corner = Vector3f()

    /** Turns [flop1] away from the back until it is clear. True when it had to turn. */
    fun apply(body: ModelPart, head: ModelPart, flop2: ModelPart, flop1: ModelPart): Boolean {
        toBody.identity().pose(body).invertAffine().pose(head).pose(flop2)
        for (turn in 0 until MAX_TURNS) {
            if (!touchesBack(flop1)) return turn > 0
            flop1.xRot += TURN
        }
        return true
    }

    private fun touchesBack(flop1: ModelPart): Boolean {
        tip.set(toBody).pose(flop1)
        for (x in EDGE_X) for (y in EDGE_Y) {
            tip.transformPosition(corner.set(x, y, EDGE_Z))
            if (corner.y > NECK && corner.y < HEM && corner.z < BACK && corner.z > FRONT) return true
        }
        return false
    }

    private fun Matrix4f.pose(part: ModelPart): Matrix4f =
        translate(part.x, part.y, part.z).rotateZYX(part.zRot, part.yRot, part.xRot)

    private companion object {
        const val MAX_TURNS = 40
        const val TURN = 0.03f

        // The near face of the `hood_flop_1` cube, in its own pixels.
        val EDGE_X = floatArrayOf(-2f, 2f)
        val EDGE_Y = floatArrayOf(5f, 9f)
        const val EDGE_Z = -3f

        // The back with its cloth, in the pixels of the body part.
        const val NECK = -0.5f
        const val HEM = 12f
        const val BACK = 2.6f
        const val FRONT = -6f
    }
}
