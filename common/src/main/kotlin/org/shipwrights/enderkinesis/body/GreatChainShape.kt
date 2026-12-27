@file:OptIn(VsBeta::class)

package org.shipwrights.enderkinesis.body

import com.google.gson.JsonParser
import org.joml.Vector3d
import org.joml.Vector3dc
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.bodies.shape.CompoundBodyShapeData
import org.valkyrienskies.mod.common.vsCore
import kotlin.math.abs
import kotlin.math.max

private const val PX = 1.0 / 16.0

/** The cuboids of models/block/[name].json in model pixels (from x, y, z, to x, y, z). The model file is the only source. */
internal fun modelCuboidsPx(name: String): List<DoubleArray> {
    val path = "assets/enderkinesis/models/block/$name.json"
    val stream = checkNotNull(GreatChainLinkMeasure::class.java.classLoader.getResourceAsStream(path)) { "$path is missing" }
    val json = stream.reader().use { JsonParser.parseReader(it).asJsonObject }
    return json.getAsJsonArray("elements").map { element ->
        val e = element.asJsonObject
        val angle = e.getAsJsonObject("rotation")?.get("angle")?.asDouble ?: 0.0
        require(angle == 0.0) { "$path: a turned element is not a box" }
        val from = e.getAsJsonArray("from")
        val to = e.getAsJsonArray("to")
        DoubleArray(6) { if (it < 3) from[it].asDouble else to[it - 3].asDouble }
    }
}

internal val GREAT_CHAIN_LINK_CUBOIDS_PX: List<DoubleArray> by lazy { modelCuboidsPx("great_chain") }

/** The floor state of the anchor; the blockstate rotations turn it. */
internal val GREAT_CHAIN_ANCHOR_CUBOIDS_PX: List<DoubleArray> by lazy { modelCuboidsPx("great_chain_anchor") }

/** kg per cubic block: the vs_mass value of an ancrite block. */
const val GREAT_CHAIN_DENSITY = 4000.0

/** One link. The long axis is body Y, the bars run along body Z, and the ring is thin along body X. */
val GREAT_CHAIN_LINK: BoxMassProperties by lazy { cuboidMassProperties(GREAT_CHAIN_LINK_CUBOIDS_PX, GREAT_CHAIN_DENSITY) }

val GREAT_CHAIN_LINK_MASS: Double get() = GREAT_CHAIN_LINK.volume * GREAT_CHAIN_DENSITY

/** The VS collision shape of a link: one box child for each cuboid. Physics, entity collision and the renderer share it. */
val greatChainLinkShape: CompoundBodyShapeData by lazy { compoundShape(GREAT_CHAIN_LINK) }

/** One box child for each model box. */
private fun compoundShape(props: BoxMassProperties): CompoundBodyShapeData = vsCore.newCompoundBodyShape(
    props.boxes.map { b ->
        CompoundBodyShapeData.Child(
            shape = vsCore.newBoxBodyShape(Vector3d(b.hx * 2.0, b.hy * 2.0, b.hz * 2.0)),
            position = Vector3d(b.cx, b.cy, b.cz),
        )
    },
)

/** Chain spacing, in blocks, from the link model: a ring whose end bars are the boxes furthest along body Y. */
internal object GreatChainLinkMeasure {
    val halfLength: Double
    val barThickness: Double

    init {
        val boxes = GREAT_CHAIN_LINK.boxes
        halfLength = boxes.maxOf { abs(it.cy) + it.hy }
        barThickness = 2.0 * boxes.maxBy { it.cy + it.hy }.hy
        require(halfLength > 2.0 * barThickness) { "the link model has no hole between its bars" }
    }

    /** Link centre to the middle of an end bar. */
    val barToCentre: Double get() = halfLength - barThickness / 2.0

    /** Interlocked links are at most this far apart: their bars touch. */
    val maxPitch: Double get() = 2.0 * (halfLength - barThickness)

    /** Links two apart turn the same way, so their bars clash when the pitch is less than this. */
    val minPitch: Double get() = halfLength
}

/**
 * The staple loop of the anchor model, read from its floor state: the top bar is the highest box, and the posts are
 * the two boxes under it. Model X runs along the hole normal, Y out of the plate, and Z along the top bar.
 */
internal object GreatChainStapleMeasure {
    /** Hole centre from the block centre, in blocks along (normal, out, across). */
    val hookOffset: Vector3dc
    val holeHalfOut: Double
    val holeHalfAcross: Double

    /** Centre of the top bar from the hook, along out. */
    val topBarOut: Double

    /** The top bar and the posts: the staple body. */
    val loopCuboids: List<DoubleArray>

    /** Every other cuboid: the block's own shape. */
    val baseCuboids: List<DoubleArray>

    init {
        val cuboids = GREAT_CHAIN_ANCHOR_CUBOIDS_PX
        val top = cuboids.maxBy { it[4] }
        val posts = cuboids.filter { it !== top && it[4] == top[1] && it[0] < top[3] && top[0] < it[3] }.sortedBy { it[2] }
        require(posts.size == 2) { "the anchor model needs two posts under the top bar, found ${posts.size}" }
        val bottom = max(posts[0][1], posts[1][1])
        val near = posts[0][5]
        val far = posts[1][2]
        require(far > near && top[1] > bottom) { "the anchor model has no staple hole" }
        hookOffset = Vector3d((top[0] + top[3]) / 2.0 - 8.0, (bottom + top[1]) / 2.0 - 8.0, (near + far) / 2.0 - 8.0).mul(PX)
        holeHalfOut = (top[1] - bottom) / 2.0 * PX
        holeHalfAcross = (far - near) / 2.0 * PX
        topBarOut = holeHalfOut + (top[4] - top[1]) / 2.0 * PX
        loopCuboids = listOf(top) + posts
        baseCuboids = cuboids.filter { c -> loopCuboids.none { it === c } }
    }
}

/**
 * The staple loop as a VS body. VS2 builds a terrain shape from at most 10 boxes and 20 contact points, and a block
 * over that limit collides as a full cube (vs-core SolidShapeUtilsImpl); the anchor model is over it.
 */
val GREAT_CHAIN_STAPLE: BoxMassProperties by lazy { cuboidMassProperties(GreatChainStapleMeasure.loopCuboids, GREAT_CHAIN_DENSITY) }

val GREAT_CHAIN_STAPLE_MASS: Double get() = GREAT_CHAIN_STAPLE.volume * GREAT_CHAIN_DENSITY

val greatChainStapleShape: CompoundBodyShapeData by lazy { compoundShape(GREAT_CHAIN_STAPLE) }
