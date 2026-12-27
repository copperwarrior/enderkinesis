package org.shipwrights.enderkinesis.item

import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.entity.Entity
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.Level
import org.shipwrights.enderkinesis.blockentity.CrepusculiteLatticeBlockEntity
import org.shipwrights.enderkinesis.physics.CrepusculiteLatticeForceInducer
import org.shipwrights.enderkinesis.physics.LatticeRegistry
import org.valkyrienskies.mod.common.getLoadedShipManagingPos
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.core.api.VsBeta

@OptIn(GameTickOnly::class, VsBeta::class)
object ShellOfTidesBinding {

    const val REACH_BLOCKS: Double = 64.0
    private const val REACH_SQ = REACH_BLOCKS * REACH_BLOCKS
    private const val NBT_ID = "EkBoundLatticeId"

    /** Keeps the lattice's id, not its position: jumps, splits, assemblies and welds change the position and the level. */
    fun bind(stack: ItemStack, lattice: CrepusculiteLatticeBlockEntity) {
        stack.orCreateTag.putLong(NBT_ID, lattice.getOrCreateShellId())
    }

    /** The bound lattice when it ticks in [level] within [REACH_BLOCKS] of [user]. The nearest one, if a copied ship has the same id. */
    fun latticeInReach(level: Level, user: Entity, stack: ItemStack): CrepusculiteLatticeBlockEntity? {
        val id = stack.tag?.getLong(NBT_ID) ?: return null
        if (id == CrepusculiteLatticeBlockEntity.NO_SHELL_ID) return null
        val lattices = LatticeRegistry.shellBound(level)
        val nearest = nearestInReach(lattices.size, REACH_SQ) { i ->
            val lattice = lattices[i]
            val d = if (lattice.shellId == id) distanceSq(level, lattice.blockPos, user) else Double.POSITIVE_INFINITY
            // VS2 assembly can leave a duplicate that ticks after the real lattice is gone.
            if (d <= REACH_SQ && level.getBlockEntity(lattice.blockPos) === lattice) d else Double.POSITIVE_INFINITY
        }
        return if (nearest < 0) null else lattices[nearest]
    }

    /** Only a ship's authority lattice pushes its sea level to physics, so nudges must go there. */
    fun oceanOwner(level: ServerLevel, lattice: CrepusculiteLatticeBlockEntity): CrepusculiteLatticeBlockEntity =
        level.getLoadedShipManagingPos(lattice.blockPos)
            ?.getAttachment(CrepusculiteLatticeForceInducer::class.java)
            ?.authorityHolder
            ?.takeUnless { it.isRemoved }
            ?: lattice

    private fun distanceSq(level: Level, pos: BlockPos, user: Entity): Double {
        val sx = pos.x + 0.5
        val sy = pos.y + 0.5
        val sz = pos.z + 0.5
        val m = level.getLoadedShipManagingPos(pos)?.transform?.shipToWorld
        val dx = (if (m == null) sx else m.m00() * sx + m.m10() * sy + m.m20() * sz + m.m30()) - user.x
        val dy = (if (m == null) sy else m.m01() * sx + m.m11() * sy + m.m21() * sz + m.m31()) - user.y
        val dz = (if (m == null) sz else m.m02() * sx + m.m12() * sy + m.m22() * sz + m.m32()) - user.z
        return dx * dx + dy * dy + dz * dz
    }
}

/** Index of the smallest [distanceSq] that is not more than [reachSq], or -1. Inline: a horn calls it each tick. */
internal inline fun nearestInReach(count: Int, reachSq: Double, distanceSq: (Int) -> Double): Int {
    var best = -1
    var bestSq = reachSq
    for (i in 0 until count) {
        val d = distanceSq(i)
        if (d < bestSq || (best < 0 && d == bestSq)) {
            best = i
            bestSq = d
        }
    }
    return best
}
