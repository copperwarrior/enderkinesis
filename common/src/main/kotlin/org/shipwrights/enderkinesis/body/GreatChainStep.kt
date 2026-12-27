package org.shipwrights.enderkinesis.body

import net.minecraft.world.entity.Entity
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.phys.Vec3
import org.shipwrights.enderkinesis.registry.EKBlocks

/** What an entity on a Great Chain link stands on, for vanilla's step, fall and landing code. */
object GreatChainStep {
    /** Longer than the rest gap that the VS primitive collision leaves under a standing entity. */
    private const val PROBE = 0.05
    private const val SUPPORT_EPSILON = 1.0e-4
    private val PROBE_DOWN = Vec3(0.0, -PROBE, 0.0)

    /**
     * An ancrite chain block when [state] (the block under the feet) is air and a link holds the grounded [entity] up,
     * so vanilla plays the chain step and fall sounds; else [state].
     */
    @JvmStatic
    fun underfoot(entity: Entity, state: BlockState): BlockState {
        if (!state.isAir || !entity.onGround()) return state
        val level = entity.level()
        val box = entity.boundingBox
        val bodies = GreatChainEntityCollision.mayMeet(box, PROBE_DOWN, level)
        if (!bodies && !GreatChainNativeEntityCollision.mayMeet(box, PROBE_DOWN, level)) return state
        var move = PROBE_DOWN
        if (bodies) move = GreatChainEntityCollision.adjustMovement(entity, move, box, level, PROBE_DOWN)
        move = GreatChainNativeEntityCollision.adjustMovement(entity, move, box, level)
        return if (move.y > -PROBE + SUPPORT_EPSILON) EKBlocks.ANCRITE_CHAIN.get().defaultBlockState() else state
    }
}
