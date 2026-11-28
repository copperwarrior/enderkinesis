@file:OptIn(GameTickOnly::class)

package org.shipwrights.enderkinesis.entity

import dev.architectury.event.events.common.PlayerEvent
import net.minecraft.core.BlockPos
import net.minecraft.resources.ResourceKey
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.sounds.SoundEvents
import net.minecraft.util.RandomSource
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.level.Level
import net.minecraft.world.level.gameevent.GameEvent
import org.joml.Vector3d
import org.shipwrights.enderkinesis.registry.EKEntities
import org.shipwrights.enderkinesis.util.blockLoaded
import org.valkyrienskies.core.api.util.GameTickOnly

/** Following tamed drakes go with their owner into the owner's new dimension. */
fun registerVoidDrakeDimensionFollow() {
    PlayerEvent.CHANGE_DIMENSION.register(::followOwnerAcross)
}

private fun followOwnerAcross(owner: ServerPlayer, from: ResourceKey<Level>, to: ResourceKey<Level>) {
    if (from == to || owner.isSpectator || !owner.isAlive) return
    val old = owner.server.getLevel(from) ?: return
    val dest = owner.serverLevel()
    if (dest.dimension() != to) return
    // Only entities of loaded chunks are in this list: a drake in an unloaded chunk does not tick, so it does not follow.
    val drakes = old.getEntities(EKEntities.VOID_DRAKE.get()) { it.ownerUUID == owner.uuid && it.followsAcross() }
    if (drakes.isEmpty()) return
    // The event can come before the owner's chunk is ticketed; a block read there must not see an empty chunk.
    dest.getChunk(owner.blockX shr CHUNK_SHIFT, owner.blockZ shr CHUNK_SHIFT)
    val arrival = VoidDrakeArrival()
    for (drake in drakes) {
        if (arrival.find(dest, owner, drake.random)) teleportAcross(drake, old, dest, arrival)
    }
}

/** The follow goal's own rule (tame, not sitting, no task), plus vanilla's leash and riding stops. */
private fun VoidDrakeEntity.followsAcross(): Boolean =
    isAlive && isTame && !isOrderedToSit && !isLeashed && !isPassenger && action == VoidDrakeAction.NONE &&
        commanderId == null && !isAiming && !isBiteAiming && !isRushing && !isDiving

private fun teleportAcross(drake: VoidDrakeEntity, old: ServerLevel, dest: ServerLevel, arrival: VoidDrakeArrival) {
    val silent = drake.isSilent
    if (!silent) old.playSound(null, drake.x, drake.y, drake.z, SoundEvents.ENDERMAN_TELEPORT, drake.soundSource, 1f, 1f)
    // The ServerLevel overload copies the entity (same UUID, tame data, name) without vanilla portal placement.
    if (!drake.teleportTo(dest, arrival.pos.x, arrival.pos.y, arrival.pos.z, emptySet(), drake.yRot, drake.xRot)) return
    val arrived = dest.getEntity(drake.uuid) as? VoidDrakeEntity ?: return
    arrived.setFlying(arrival.flying)
    dest.gameEvent(GameEvent.TELEPORT, arrived.position(), GameEvent.Context.of(arrived))
    if (!silent) dest.playSound(null, arrived.x, arrived.y, arrived.z, SoundEvents.ENDERMAN_TELEPORT, arrived.soundSource, 1f, 1f)
}

/** The one safe arrival rule of every drake teleport to its owner: their deck, standable ground, else a free hover spot. */
internal class VoidDrakeArrival {
    val pos = Vector3d()
    var flying = false
    private val cursor = BlockPos.MutableBlockPos()
    private val cell = BlockPos.MutableBlockPos()

    fun find(level: ServerLevel, owner: LivingEntity, random: RandomSource): Boolean {
        flying = false
        if (onDeck(level, owner, random) || onGround(level, owner, random)) return true
        flying = true
        return hover(level, owner, random)
    }

    private fun onDeck(level: ServerLevel, owner: LivingEntity, random: RandomSource): Boolean {
        val ship = owner.deckShipUnder() ?: return false
        ship.transform.worldToShip.transformPosition(pos.set(owner.x, owner.y, owner.z))
        if (!level.randomStandable(pos.x, pos.y, pos.z, SPREAD, RISE, random, TRIES, cursor, cell, OWNER_KEEP_OUT)) return false
        ship.transform.shipToWorld.transformPosition(pos.set(cell.x + HALF, cell.y.toDouble(), cell.z + HALF))
        return true
    }

    private fun onGround(level: ServerLevel, owner: LivingEntity, random: RandomSource): Boolean {
        if (!level.randomStandable(owner.x, owner.y, owner.z, SPREAD, RISE, random, TRIES, cursor, cell, OWNER_KEEP_OUT)) return false
        pos.set(cell.x + HALF, cell.y.toDouble(), cell.z + HALF)
        return true
    }

    private fun hover(level: ServerLevel, owner: LivingEntity, random: RandomSource): Boolean {
        val start = random.nextInt(HOVER_SIDES)
        for (i in 0 until HOVER_SPOTS) {
            hoverOffset(i, start, pos).add(owner.x, owner.y, owner.z)
            if (!level.blockLoaded(cursor.set(pos.x, pos.y, pos.z))) continue
            val box = EKEntities.VOID_DRAKE.get().getAABB(pos.x, pos.y, pos.z)
            if (level.noCollision(box) && !level.containsAnyLiquid(box)) return true
        }
        return false
    }
}

/** Sets [out] to the [i]th hover offset from the owner's feet: the four sides from side [start], then straight above. */
internal fun hoverOffset(i: Int, start: Int, out: Vector3d): Vector3d {
    require(i in 0 until HOVER_SPOTS) { "hover spot $i" }
    if (i == HOVER_SIDES) return out.set(0.0, HOVER_ABOVE, 0.0)
    return when ((start + i) and (HOVER_SIDES - 1)) {
        0 -> out.set(HOVER_SIDE, HOVER_UP, 0.0)
        1 -> out.set(0.0, HOVER_UP, HOVER_SIDE)
        2 -> out.set(-HOVER_SIDE, HOVER_UP, 0.0)
        else -> out.set(0.0, HOVER_UP, -HOVER_SIDE)
    }
}

internal const val HOVER_SIDES = 4
internal const val HOVER_SPOTS = HOVER_SIDES + 1
internal const val HOVER_SIDE = 1.5
internal const val HOVER_UP = 1.0
internal const val HOVER_ABOVE = 2.0
private const val SPREAD = 3
private const val RISE = 2
private const val TRIES = 10
/** The 3x3 columns around the owner stay free, so a teleport never drops the drake onto them. */
private const val OWNER_KEEP_OUT = 1
private const val HALF = 0.5
private const val CHUNK_SHIFT = 4
