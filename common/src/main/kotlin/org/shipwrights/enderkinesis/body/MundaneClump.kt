package org.shipwrights.enderkinesis.body

/**
 * One rotated cube of the Mundane Stone clump, in the artist's model frame: [x], [y], [z] and the turn are the part pose
 * (pixels, radians) under the model root; the cube is [sizePx] wide with its centre [centreYPx] above the part origin.
 */
class ClumpCube(
    val x: Float,
    val y: Float,
    val z: Float,
    val rx: Float,
    val ry: Float,
    val rz: Float,
    val sizePx: Float,
    val centreYPx: Float,
    val texU: Int,
    val texV: Int,
)

/** Pixel height of the model root pivot. */
const val CLUMP_ROOT_Y_PX = 24f

/** The pose of the big cube under the root. Its centre is the origin of the block frame that the body shape uses. */
const val CLUMP_ANCHOR_Y_PX = -5f

/** The one table for the model, the collision shape and the mass data. */
val MUNDANE_CLUMP_CUBES: List<ClumpCube> = listOf(
    ClumpCube(-0.0935f, -8.691f, 4.3746f, -0.995f, -0.2407f, 1.5051f, 8f, -4f, 0, 32),
    ClumpCube(-6.0935f, -6.691f, -0.6254f, 3.1413f, -0.1915f, 2.3237f, 8f, -4f, 0, 32),
    ClumpCube(3.6724f, -7.2835f, -4.1445f, 1.7011f, 0.5031f, 1.4997f, 8f, -4f, 0, 32),
    ClumpCube(0f, CLUMP_ANCHOR_Y_PX, 0f, 0.7854f, 0f, 0.5236f, 16f, 0f, 0, 0),
)
