package org.shipwrights.enderkinesis.compat.kelvin

import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.nbt.CompoundTag
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState
import org.shipwrights.enderkinesis.blockentity.GasVentBlockEntity
import org.shipwrights.enderkinesis.spell.GasKind
import org.valkyrienskies.kelvin.KelvinMod
import org.valkyrienskies.kelvin.api.DuctNetwork
import org.valkyrienskies.kelvin.api.DuctNodePos
import org.valkyrienskies.kelvin.api.GasType
import org.valkyrienskies.kelvin.api.nodes.TankDuctNode
import org.valkyrienskies.kelvin.util.INodeBlock
import org.valkyrienskies.kelvin.util.INodeBlockEntity
import org.valkyrienskies.kelvin.util.KelvinExtensions.toDuctNodePos

internal enum class VentMode { FIELD, DUCT_TO_FIELD, FIELD_TO_DUCT }

/** Kelvin's default pipe limits (PipeDuctNode.DEFAULT), so a duct fails before the vent (user decision). */
internal class KelvinVentNode(pos: DuctNodePos, val token: Long) : TankDuctNode(
    pos, volume = NODE_VOLUME, maxPressure = PIPE_MAX_PRESSURE, maxTemperature = PIPE_MAX_TEMPERATURE,
    heatCapacity = PIPE_HEAT_CAPACITY,
) {
    companion object {
        /** 1 m³, so one cell amount at ship scale 1 reads as 1 atm in the node. */
        const val NODE_VOLUME = 1.0
        const val PIPE_MAX_PRESSURE = 16_375_049.0
        const val PIPE_MAX_TEMPERATURE = 1478.0
        const val PIPE_HEAT_CAPACITY = 449.0
    }
}

/** Null before Kelvin starts its server network and after it stops. */
internal fun serverKelvin(): DuctNetwork<ServerLevel>? = KelvinMod.forceGetKelvin().takeUnless { it.disabled }

internal class KelvinGasVentBlockEntity(pos: BlockPos, state: BlockState) : GasVentBlockEntity(pos, state), INodeBlockEntity {
    private var nodePos: DuctNodePos? = null
    private var backPos: DuctNodePos? = null
    private var frontPos: DuctNodePos? = null
    private var neighboursFor: Direction? = null
    private var pending: CompoundTag? = null
    private var pendingToken = 0L

    /** Feeds of a Hrass Sack or a drake into a duct-fed vent, in cell units by kind, until the next pass sends them. */
    val fed = FloatArray(GasKind.entries.size)

    // Server thread only. Scratch for the vent pass.
    val moved = FloatArray(GasKind.entries.size)
    val foreign = ArrayList<GasType>()

    override fun getDuctNodePosition(): DuctNodePos {
        nodePos?.let { return it }
        val lvl = checkNotNull(level) { "gas vent at $worldPosition has no level" }
        return worldPosition.toDuctNodePos(lvl.dimension().location()).also { nodePos = it }
    }

    /** The mode that the ducts joined to the vent node set. A back duct wins over a front duct (user decision). */
    fun mode(kelvin: DuctNetwork<ServerLevel>, front: Direction): VentMode {
        val self = getDuctNodePosition()
        val node = kelvin.getNodeAt(self) ?: return VentMode.FIELD
        if (neighboursFor != front) {
            val dimension = self.dimensionId
            backPos = worldPosition.relative(front.opposite).toDuctNodePos(dimension)
            frontPos = worldPosition.relative(front).toDuctNodePos(dimension)
            neighboursFor = front
        }
        var back = false
        var ahead = false
        for (edge in node.nodeEdges) {
            if (edge.unloaded) continue
            val other = if (edge.nodeA == self) edge.nodeB else edge.nodeA
            if (other == backPos) back = true else if (other == frontPos) ahead = true
        }
        return when {
            back -> VentMode.DUCT_TO_FIELD
            ahead -> VentMode.FIELD_TO_DUCT
            else -> VentMode.FIELD
        }
    }

    override fun saveAdditional(tag: CompoundTag) {
        super.saveAdditional(tag)
        if (level?.isClientSide != false) return
        val held = pending
        if (held != null) {
            tag.put(NODE_DATA, held.getCompound(NODE_DATA))
            tag.putLong(NODE_TOKEN, pendingToken)
            return
        }
        val kelvin = serverKelvin() ?: return
        val node = kelvin.getNodeAt(getDuctNodePosition()) as? KelvinVentNode ?: return
        saveData(tag, node.pos)
        tag.putLong(NODE_TOKEN, node.token)
    }

    override fun load(tag: CompoundTag) {
        super.load(tag)
        if (!tag.contains(NODE_DATA)) return
        pending = CompoundTag().apply { put(NODE_DATA, tag.getCompound(NODE_DATA).copy()) }
        pendingToken = tag.getLong(NODE_TOKEN)
        // A VS2 or contraption move loads into a placed block entity; a chunk load sets the level later.
        val lvl = level as? ServerLevel ?: return
        ensureNode(lvl)
    }

    /**
     * Places a missing node, and applies saved node data only when it is newer than the live node. Kelvin keeps simulating
     * a node after its chunk unloads, so on a chunk reload the live node is right and the save is old; Clockwork's rule
     * can copy or delete gas there.
     */
    fun ensureNode(level: ServerLevel) {
        val kelvin = serverKelvin() ?: return
        val at = getDuctNodePosition()
        val live = kelvin.getNodeAt(at)
        val tag = pending
        if (tag == null) {
            if (live == null) placeNode(level)
            return
        }
        pending = null
        if (live is KelvinVentNode && live.token == pendingToken) return
        if (live == null) placeNode(level)
        if (kelvin.getNodeAt(at) != null) loadData(tag, at)
    }

    private fun placeNode(level: ServerLevel) {
        (blockState.block as? INodeBlock)?.nodePlace(blockState, level, worldPosition, Blocks.AIR.defaultBlockState(), false)
        // A duct beside the vent may have looked for this node before it came back.
        level.updateNeighborsAt(worldPosition, blockState.block)
    }

    private companion object {
        const val NODE_DATA = "kelvin_node_data"
        const val NODE_TOKEN = "enderkinesis_node_token"
    }
}
