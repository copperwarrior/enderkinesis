@file:OptIn(GameTickOnly::class)

package org.shipwrights.enderkinesis.entity

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sqrt
import net.minecraft.core.BlockPos
import net.minecraft.nbt.CompoundTag
import net.minecraft.server.level.ServerLevel
import org.joml.Vector3d
import org.shipwrights.enderkinesis.body.GREAT_CHAIN_LINK
import org.shipwrights.enderkinesis.body.GreatChainNative
import org.shipwrights.enderkinesis.body.NativeGreatChain
import org.shipwrights.enderkinesis.body.greatChainNative
import org.shipwrights.enderkinesis.client.GreatChainNativeClient
import org.shipwrights.enderkinesis.vine.gripTangent
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.shipObjectWorld

/** One walk over a village chain: the two ends (ship, anchor block, deck step-off cell), all in shipyard blocks. */
class ChainLeg(
    val fromShip: Long, val fromAnchor: BlockPos, val fromStep: BlockPos,
    val toShip: Long, val toAnchor: BlockPos, val toStep: BlockPos,
) {
    fun save(): CompoundTag = CompoundTag().apply {
        putLong("FromShip", fromShip)
        putLong("FromAnchor", fromAnchor.asLong())
        putLong("FromStep", fromStep.asLong())
        putLong("ToShip", toShip)
        putLong("ToAnchor", toAnchor.asLong())
        putLong("ToStep", toStep.asLong())
    }

    companion object {
        fun load(tag: CompoundTag) = ChainLeg(
            tag.getLong("FromShip"), BlockPos.of(tag.getLong("FromAnchor")), BlockPos.of(tag.getLong("FromStep")),
            tag.getLong("ToShip"), BlockPos.of(tag.getLong("ToAnchor")), BlockPos.of(tag.getLong("ToStep")),
        )
    }
}

/**
 * The upright walk of one Name Eater over one chain, kinematic: ON from the deck step-off cell to the first node, CHAIN
 * along the smoothed top line of the live nodes, OFF to the far step-off cell. The server owns it. A client places the
 * walker on its own copy of the chain from the synced anchors and grip, so it stays on the links that client draws.
 */
class NameEaterChainWalk(private val eater: NameEaterEntity) {
    enum class Phase { NONE, ON, CHAIN, OFF }

    var phase = Phase.NONE
        private set
    var leg: ChainLeg? = null
        private set
    var grip = 0.0
        private set

    /** Sine of the walk slope this tick, for the body pitch; positive uphill. */
    var sinPitch = 0.0
        private set

    // Line phases: blocks walked of the current ON or OFF line.
    private var lineWalked = 0.0

    // The far end of the chain in the OFF ship's frame, taken when CHAIN ends, so OFF does not need the chain.
    private val offStart = Vector3d()

    private var nodes = DoubleArray(INITIAL_NODES * 3)
    private var cached: NativeGreatChain? = null
    private val point = DoubleArray(3)
    private val world = Vector3d()
    private val target = Vector3d()

    val active: Boolean get() = phase != Phase.NONE

    fun start(leg: ChainLeg) {
        this.leg = leg
        phase = Phase.ON
        lineWalked = 0.0
        cached = null
        eater.onChainWalkChanged()
    }

    fun clear() {
        leg = null
        phase = Phase.NONE
        cached = null
        sinPitch = 0.0
        eater.onChainWalkChanged()
    }

    /** Server, before vanilla's travel: moves the walker one tick. Returns false when the chain broke under it. */
    fun serverStep(level: ServerLevel): Boolean {
        val leg = leg ?: return true
        return when (phase) {
            Phase.NONE -> true
            Phase.ON -> stepOn(level, leg)
            Phase.CHAIN -> stepChain(level, leg)
            Phase.OFF -> {
                stepOff(level, leg)
                true
            }
        }
    }

    private fun stepOn(level: ServerLevel, leg: ChainLeg): Boolean {
        val state = serverNodes(level, leg)
        if (state == ChainState.BROKEN) return false
        if (state == ChainState.WAITING || !shipCell(level, leg.fromShip, leg.fromStep, world)) return true
        val count = nodeCount
        val startGrip = if (forward) 0.0 else (count - 1).toDouble()
        chainTopPoint(nodes, count, startGrip, topOffset, point)
        target.set(point[0], point[1], point[2])
        if (walkLine(world, target)) {
            grip = startGrip
            phase = Phase.CHAIN
            eater.onChainWalkChanged()
        }
        return true
    }

    private fun stepChain(level: ServerLevel, leg: ChainLeg): Boolean {
        val state = serverNodes(level, leg)
        if (state == ChainState.BROKEN) return false
        if (state == ChainState.WAITING) return true
        val count = nodeCount
        val dir = if (forward) 1 else -1
        // Last tick's slope sets this tick's pace; it changes little in one step.
        grip = advanceGrip(nodes, count, grip, dir, NameEaterEntity.WALK_GROUND_SPEED * slopeSpeedScale(sinPitch))
        place(count, dir)
        eater.syncGrip(grip.toFloat())
        val end = if (dir > 0) (count - 1).toDouble() else 0.0
        if (abs(grip - end) < END_EPSILON) {
            val ship = level.shipObjectWorld.loadedShips.getById(leg.toShip) ?: return true
            ship.transform.worldToShip.transformPosition(offStart.set(eater.x, eater.y, eater.z))
            lineWalked = 0.0
            phase = Phase.OFF
            sinPitch = 0.0
            eater.onChainWalkChanged()
        }
        return true
    }

    private fun stepOff(level: ServerLevel, leg: ChainLeg) {
        val ship = level.shipObjectWorld.loadedShips.getById(leg.toShip) ?: return
        ship.transform.shipToWorld.transformPosition(offStart, world)
        if (!shipCell(level, leg.toShip, leg.toStep, target)) return
        if (walkLine(world, target)) clear()
    }

    /** Client: places the walker on this client's copy of the chain. False when that chain is not here. */
    fun clientStep(from: BlockPos, to: BlockPos, syncedGrip: Float): Boolean {
        val count = clientNodes(from, to)
        if (count < 2) return false
        grip = syncedGrip.toDouble().coerceIn(0.0, (count - 1).toDouble())
        place(count, if (forward) 1 else -1)
        return true
    }

    private fun place(count: Int, dir: Int) {
        chainTopPoint(nodes, count, grip, topOffset, point)
        eater.setPos(point[0], point[1], point[2])
        val tx = gripTangent(nodes, count, grip, 0) * dir
        val ty = gripTangent(nodes, count, grip, 1) * dir
        val tz = gripTangent(nodes, count, grip, 2) * dir
        val length = sqrt(tx * tx + ty * ty + tz * tz)
        sinPitch = if (length > 0.0) ty / length else 0.0
        if (tx * tx + tz * tz > 0.0) eater.faceYaw(Math.toDegrees(atan2(-tx, tz)).toFloat())
    }

    /** Moves the walker one tick from [from] toward [to]; true once it is there. */
    private fun walkLine(from: Vector3d, to: Vector3d): Boolean {
        val dx = to.x - from.x
        val dy = to.y - from.y
        val dz = to.z - from.z
        val length = sqrt(dx * dx + dy * dy + dz * dz)
        lineWalked += NameEaterEntity.WALK_GROUND_SPEED
        val t = if (length > 0.0) (lineWalked / length).coerceAtMost(1.0) else 1.0
        eater.setPos(from.x + dx * t, from.y + dy * t, from.z + dz * t)
        if (dx * dx + dz * dz > 0.0) eater.faceYaw(Math.toDegrees(atan2(-dx, dz)).toFloat())
        return t >= 1.0
    }

    private fun shipCell(level: ServerLevel, shipId: Long, cell: BlockPos, out: Vector3d): Boolean {
        val ship = level.shipObjectWorld.loadedShips.getById(shipId) ?: return false
        ship.transform.shipToWorld.transformPosition(out.set(cell.x + HALF, cell.y.toDouble(), cell.z + HALF))
        return true
    }

    private enum class ChainState { LIVE, WAITING, BROKEN }

    private var nodeCount = 0

    // True when the walk runs from the chain's node 0 to its last node.
    private var forward = true

    /** Copies the walked chain's nodes. A record that still joins both anchors but has no live chain waits; none is broken. */
    private fun serverNodes(level: ServerLevel, leg: ChainLeg): ChainState {
        val chains = level.shipObjectWorld.allChains
        // A cut or rebuild makes a new chain id; the record that joins both anchors is the one to walk.
        var record = cached?.takeIf { chains.getById(it.chainId) != null && joins(it.anchorA?.pos, it.anchorB?.pos, leg) }
        if (record == null) {
            val (id, _) = GreatChainNative.chainBetween(level, leg.fromAnchor, leg.toAnchor) ?: return ChainState.BROKEN
            record = level.greatChainNative.chains[id] ?: return ChainState.BROKEN
            cached = record
        }
        forward = record.anchorA?.pos == leg.fromAnchor
        val chain = chains.getById(record.chainId) ?: return ChainState.WAITING
        nodeCount = copy { chain.copyNodePositions(it) }
        return if (nodeCount < 2) ChainState.WAITING else ChainState.LIVE
    }

    private fun clientNodes(from: BlockPos, to: BlockPos): Int {
        val entries = GreatChainNativeClient.entries
        for (i in entries.indices) {
            val e = entries[i]
            val a = e.anchorA?.pos ?: continue
            val b = e.anchorB?.pos ?: continue
            if (!(a == from && b == to) && !(a == to && b == from)) continue
            forward = a == from
            nodeCount = copy { GreatChainNativeClient.copyNodes(e.chainId, it, 1.0) }
            return nodeCount
        }
        return 0
    }

    private inline fun copy(fill: (DoubleArray) -> Int): Int {
        var n = fill(nodes)
        if (n * 3 > nodes.size) {
            nodes = DoubleArray(n * 3)
            n = fill(nodes)
        }
        return n
    }

    private fun joins(a: BlockPos?, b: BlockPos?, leg: ChainLeg): Boolean =
        (a == leg.fromAnchor && b == leg.toAnchor) || (a == leg.toAnchor && b == leg.fromAnchor)

    fun save(tag: CompoundTag) {
        val leg = leg ?: return
        tag.put(TAG_LEG, leg.save())
        tag.putString(TAG_PHASE, phase.name)
        tag.putDouble(TAG_GRIP, grip)
        tag.putDouble(TAG_LINE, lineWalked)
        tag.putDouble("OffX", offStart.x)
        tag.putDouble("OffY", offStart.y)
        tag.putDouble("OffZ", offStart.z)
    }

    fun load(tag: CompoundTag) {
        if (!tag.contains(TAG_LEG)) return
        leg = ChainLeg.load(tag.getCompound(TAG_LEG))
        phase = Phase.entries.firstOrNull { it.name == tag.getString(TAG_PHASE) } ?: Phase.NONE
        grip = tag.getDouble(TAG_GRIP)
        lineWalked = tag.getDouble(TAG_LINE)
        offStart.set(tag.getDouble("OffX"), tag.getDouble("OffY"), tag.getDouble("OffZ"))
        if (phase == Phase.NONE) leg = null
        eater.onChainWalkChanged()
    }

    private companion object {
        const val INITIAL_NODES = 64
        const val END_EPSILON = 1.0e-3
        const val HALF = 0.5
        const val TAG_LEG = "ChainLeg"
        const val TAG_PHASE = "ChainPhase"
        const val TAG_GRIP = "ChainGrip"
        const val TAG_LINE = "ChainLine"

        // Feet on the top of a link that stands on edge: half the link's wide side above the node line.
        val topOffset: Double by lazy {
            GREAT_CHAIN_LINK.boxes.maxOf { maxOf(abs(it.cx) + it.hx, abs(it.cz) + it.hz) }
        }
    }
}
