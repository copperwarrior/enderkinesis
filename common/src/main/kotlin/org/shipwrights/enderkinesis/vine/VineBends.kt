package org.shipwrights.enderkinesis.vine

import kotlin.math.floor
import net.minecraft.core.BlockPos
import net.minecraft.world.phys.shapes.Shapes
import net.minecraft.world.phys.shapes.VoxelShape
import org.joml.Matrix4dc
import org.joml.Vector3d

/** Share of the particle radius at which a link counts as inside a block; under 1, so a node at rest is outside. */
private const val SKIN = 0.9
/** A link looks at the blocks again when a node moved this far (squared), or after this time for changed blocks. */
private const val MOVED_SQ = 0.02 * 0.02
private const val RECHECK_TICKS = 20L
private const val MIN_SPAN = 1e-6
/** Cells on one side of a link's search box; a stretched link past it stays straight. */
private const val MAX_CELLS = 5
private const val NO_BEND = -1
private const val FACES = 6

/**
 * Where the long links of a light vine go round block edges. Only the nodes collide, so the straight line between two
 * nodes on two faces of a hull goes through the edge. Each link keeps the two faces, and looks at blocks only when it moves.
 */
internal class VineBends(width: Double, private val shapeAt: (BlockPos) -> VoxelShape?) {
    private val skin = vineParticleRadius(width) * SKIN
    private var toLocal: Matrix4dc? = null
    private var toWorld: Matrix4dc? = null
    private var now = 0L
    private var links = 0
    // Per link: the local ends of the last look, then the planes of the two faces and the share along of the bend.
    private var ends = DoubleArray(0)
    private var planes = DoubleArray(0)
    private var axes = IntArray(0)
    private var looked = LongArray(0)

    private val a = Vector3d()
    private val b = Vector3d()
    private val pos = BlockPos.MutableBlockPos()
    private val span = BoxSpan()

    // The union of the boxes that this link goes through.
    private var inAt = 0.0
    private var outAt = 0.0
    private var inFace = NO_BEND
    private var outFace = NO_BEND
    private var inPlane = 0.0
    private var outPlane = 0.0
    private var inDepth = 0.0
    private var outDepth = 0.0

    /** The frame of the blocks for the next [bend] calls: a ship's transforms, or null for the world. */
    fun moveTo(worldToLocal: Matrix4dc?, localToWorld: Matrix4dc?, now: Long) {
        toLocal = worldToLocal
        toWorld = localToWorld
        this.now = now
    }

    /** Forgets each kept face, for a new frame. */
    fun clear() {
        links = 0
    }

    /** The world point where link [link] of the world nodes [p] goes round an edge, into [out]; false when it does not. */
    fun bend(link: Int, p: DoubleArray, out: Vector3d): Boolean {
        val k = link * 3
        a.set(p[k], p[k + 1], p[k + 2])
        b.set(p[k + 3], p[k + 4], p[k + 5])
        toLocal?.let { it.transformPosition(a); it.transformPosition(b) }
        grow(link + 1)
        if (isStale(link)) look(link)
        if (axes[link * 2] == NO_BEND) return false
        out.set(a).lerp(b, planes[k + 2])
        out.setComponent(axes[link * 2], planes[k])
        out.setComponent(axes[link * 2 + 1], planes[k + 1])
        toWorld?.transformPosition(out)
        return true
    }

    private fun grow(count: Int) {
        if (looked.size < count) {
            ends = ends.copyOf(count * 2 * 6); planes = planes.copyOf(count * 2 * 3)
            axes = axes.copyOf(count * 2 * 2); looked = looked.copyOf(count * 2)
        }
        while (links < count) looked[links++] = Long.MIN_VALUE
    }

    private fun isStale(link: Int): Boolean {
        val at = looked[link]
        if (at == Long.MIN_VALUE || now - at >= RECHECK_TICKS || now < at) return true
        val e = link * 6
        return a.distanceSquared(ends[e], ends[e + 1], ends[e + 2]) > MOVED_SQ ||
            b.distanceSquared(ends[e + 3], ends[e + 4], ends[e + 5]) > MOVED_SQ
    }

    private fun look(link: Int) {
        looked[link] = now
        val e = link * 6
        ends[e] = a.x; ends[e + 1] = a.y; ends[e + 2] = a.z
        ends[e + 3] = b.x; ends[e + 4] = b.y; ends[e + 5] = b.z
        axes[link * 2] = NO_BEND
        if (!a.isFinite || !b.isFinite || !throughBlocks()) return
        val from = inFace / 2
        val to = outFace / 2
        // In and out on one axis is a flat face or a thin wall; there is no edge between the two.
        if (inFace == NO_BEND || outFace == NO_BEND || from == to) return
        axes[link * 2] = from
        axes[link * 2 + 1] = to
        planes[link * 3] = inPlane
        planes[link * 3 + 1] = outPlane
        planes[link * 3 + 2] = (inAt + outAt) * 0.5
    }

    /** Joins the spans of all boxes on the link; false when there is none. */
    private fun throughBlocks(): Boolean {
        inAt = 2.0; outAt = -1.0; inDepth = 0.0; outDepth = 0.0; inFace = NO_BEND; outFace = NO_BEND
        val x0 = cell(minOf(a.x, b.x) - skin); val x1 = cell(maxOf(a.x, b.x) + skin)
        val y0 = cell(minOf(a.y, b.y) - skin); val y1 = cell(maxOf(a.y, b.y) + skin)
        val z0 = cell(minOf(a.z, b.z) - skin); val z1 = cell(maxOf(a.z, b.z) + skin)
        if (x1 - x0 >= MAX_CELLS || y1 - y0 >= MAX_CELLS || z1 - z0 >= MAX_CELLS) return false
        for (x in x0..x1) for (y in y0..y1) for (z in z0..z1) {
            val cx = x.toDouble(); val cy = y.toDouble(); val cz = z.toDouble()
            // Most cells of the search box are off the line, so no block is read for them.
            if (!span.clip(a, b, cx, cy, cz, cx + 1, cy + 1, cz + 1, skin)) continue
            val shape = shapeAt(pos.set(x, y, z)) ?: continue
            if (shape.isEmpty) continue
            if (shape === Shapes.block()) join()
            else for (box in shape.toAabbs()) {
                if (span.clip(a, b, cx + box.minX, cy + box.minY, cz + box.minZ, cx + box.maxX, cy + box.maxY, cz + box.maxZ, skin)) join()
            }
        }
        return outAt > inAt
    }

    /** An end inside two boxes at a seam takes the face of the box that it is deeper in; the seam itself is no face. */
    private fun join() {
        if (span.inAt <= 0.0) {
            if (span.inDepth > inDepth) { inDepth = span.inDepth; inAt = 0.0; inFace = span.inFace; inPlane = span.inPlane }
        } else if (inDepth == 0.0 && span.inAt < inAt) {
            inAt = span.inAt; inFace = span.inFace; inPlane = span.inPlane
        }
        if (span.outAt >= 1.0) {
            if (span.outDepth > outDepth) { outDepth = span.outDepth; outAt = 1.0; outFace = span.outFace; outPlane = span.outPlane }
        } else if (outDepth == 0.0 && span.outAt > outAt) {
            outAt = span.outAt; outFace = span.outFace; outPlane = span.outPlane
        }
    }

    private fun cell(v: Double): Int = floor(v).toInt()
}

/** The part of a line inside one box, with the face and plane at each end; an end inside the box gets its nearest face. */
private class BoxSpan {
    var inAt = 0.0; var outAt = 0.0
    var inFace = 0; var outFace = 0
    var inPlane = 0.0; var outPlane = 0.0
    var inDepth = 0.0; var outDepth = 0.0
    private val planes = DoubleArray(FACES)

    @Suppress("LongParameterList") // A line, a box and its margin.
    fun clip(
        a: Vector3d, b: Vector3d, x0: Double, y0: Double, z0: Double, x1: Double, y1: Double, z1: Double, skin: Double,
    ): Boolean {
        planes[0] = x0 - skin; planes[1] = x1 + skin
        planes[2] = y0 - skin; planes[3] = y1 + skin
        planes[4] = z0 - skin; planes[5] = z1 + skin
        inAt = Double.NEGATIVE_INFINITY; outAt = Double.POSITIVE_INFINITY
        for (axis in 0..2) {
            val lo = axis * 2
            val from = a.get(axis)
            val step = b.get(axis) - from
            if (step == 0.0) {
                if (from <= planes[lo] || from >= planes[lo + 1]) return false
                continue
            }
            val near = if (step > 0) lo else lo + 1
            val far = if (step > 0) lo + 1 else lo
            val tNear = (planes[near] - from) / step
            val tFar = (planes[far] - from) / step
            if (tNear > inAt) { inAt = tNear; inFace = near }
            if (tFar < outAt) { outAt = tFar; outFace = far }
        }
        if (minOf(outAt, 1.0) - maxOf(inAt, 0.0) < MIN_SPAN) return false
        inDepth = 0.0; outDepth = 0.0
        if (inAt <= 0.0) { inFace = nearestFace(a); inDepth = depth(a, inFace) }
        if (outAt >= 1.0) { outFace = nearestFace(b); outDepth = depth(b, outFace) }
        inPlane = planes[inFace]; outPlane = planes[outFace]
        return true
    }

    private fun nearestFace(p: Vector3d): Int {
        var best = 0
        for (face in 1 until FACES) if (depth(p, face) < depth(p, best)) best = face
        return best
    }

    private fun depth(p: Vector3d, face: Int): Double = p.get(face / 2).let { if (face % 2 == 0) it - planes[face] else planes[face] - it }
}
