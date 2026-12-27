package org.shipwrights.enderkinesis.body

import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.world.entity.player.Player
import net.minecraft.world.level.Level
import net.minecraft.world.phys.BlockHitResult
import net.minecraft.world.phys.HitResult
import org.valkyrienskies.mod.common.toWorldCoordinates

/** Great Chain links block the use rays that items cast for themselves. */
object GreatChainOcclusion {

    /** A miss at the link when a link is nearer than the block of [result]; null when the use goes on. */
    @JvmStatic
    fun blockedUse(level: Level, player: Player, result: BlockHitResult): BlockHitResult? {
        if (result.type == HitResult.Type.MISS) return null
        if (!GreatChainEntityCollision.mayCollide(level) && !GreatChainNativeEntityCollision.mayCollide(level)) return null
        val eye = player.eyePosition
        val look = player.getViewVector(1f)
        // A ship block hit can carry a shipyard location.
        val limit = eye.distanceTo(level.toWorldCoordinates(result.location))
        val ray = GreatChainRay.forSide(level)
        val t = ray.cast(level, eye.x, eye.y, eye.z, look.x, look.y, look.z, limit)
        if (ray.key == NO_GREAT_CHAIN_LINK) return null
        val at = eye.add(look.scale(t))
        return BlockHitResult.miss(at, Direction.getNearest(look.x, look.y, look.z), BlockPos.containing(at))
    }
}
