package org.shipwrights.enderkinesis.teleport

import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.Entity
import net.minecraft.world.level.levelgen.Heightmap
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec3
import org.joml.Vector3d
import org.joml.primitives.AABBd
import org.valkyrienskies.mod.common.dimensionId
import org.valkyrienskies.mod.common.shipObjectWorld
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.util.GameTickOnly

/**
 * Finds a "suitably open" landing spot in a target dimension and moves entities there, giving up
 * after a handful of tries (as requested in the design).
 */
@OptIn(GameTickOnly::class, VsBeta::class)
object SafeTeleporter {

    private const val MAX_TRIES = 8

    /** The volume a landing spot must keep clear: a 1x3x1 column on top of solid ground. */
    private const val CLEAR_HEIGHT = 3

    /** Closed-ceiling dims (Nether): keep the ship box this far below the logical roof so it
     *  stays clear of the patchy bedrock layer, and this far above the dimension floor. */
    private const val SHIP_CEILING_MARGIN = 8
    private const val SHIP_FLOOR_MARGIN = 5
    private const val LANDING_Y_STRIDE = 3
    /** 160 steps of 3 blocks cover the full 384-block build band from any start. */
    private const val LANDING_Y_MAX_STEPS = 160

    /**
     * Picks a safe block within [searchRadius] of the scaled source coordinates, or null if no
     * candidate was found within [MAX_TRIES] attempts.
     */
    fun findSafeSpot(
        target: ServerLevel,
        approxX: Int,
        approxZ: Int,
        searchRadius: Int = 48,
    ): BlockPos? {
        val rand = target.random
        repeat(MAX_TRIES) {
            val x = approxX + rand.nextInt(searchRadius * 2 + 1) - searchRadius
            val z = approxZ + rand.nextInt(searchRadius * 2 + 1) - searchRadius
            // Force the chunk to load before sampling; reading blocks/heightmap from an unloaded
            // cross-dimension chunk is what was blowing up.
            target.getChunk(x shr 4, z shr 4)
            if (target.dimensionType().hasCeiling()) {
                openSpotBelowCeiling(target, x, z)?.let { return it }
                return@repeat
            }
            val surface = target.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z)
            val feet = BlockPos(x, surface, z)
            if (isOpen(target, feet)) return feet
        }
        return null
    }

    /**
     * World position of an open deck spot on a random loaded ship in [level], or null.
     * VS2 keeps a ship loaded only while a player is near it.
     */
    fun findShipDeck(level: ServerLevel): Vec3? {
        val rand = level.random
        val dimId = level.dimensionId
        val ships = level.shipObjectWorld.loadedShips.filter { it.chunkClaimDimension == dimId }.shuffled()
        for (ship in ships.take(MAX_TRIES)) {
            val box = ship.shipAABB ?: continue
            repeat(MAX_TRIES) {
                val x = box.minX() + rand.nextInt(box.maxX() - box.minX())
                val z = box.minZ() + rand.nextInt(box.maxZ() - box.minZ())
                // The heightmap is read in shipyard coords: the shipyard chunks are ordinary chunks.
                val top = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z)
                val feet = BlockPos(x, top, z)
                if (top > box.minY() && isOpen(level, feet)) {
                    val world = ship.shipToWorld.transformPosition(Vector3d(x + 0.5, top.toDouble(), z + 0.5))
                    return Vec3(world.x, world.y, world.z)
                }
            }
        }
        return null
    }

    /** In a dimension with a ceiling (Nether) the heightmap gives the bedrock roof. */
    private fun openSpotBelowCeiling(target: ServerLevel, x: Int, z: Int): BlockPos? {
        val top = target.minBuildHeight + target.dimensionType().logicalHeight() - SHIP_CEILING_MARGIN
        val cursor = BlockPos.MutableBlockPos()
        for (y in top downTo target.minBuildHeight + 2) {
            if (isOpen(target, cursor.set(x, y, z))) return cursor.immutable()
        }
        return null
    }

    /**
     * Plain OBB-vs-blocks test: the landing box must sit on sturdy ground and overlap only
     * non-solid, fluid-free blocks. No entity collision / voxel polygon intersection.
     */
    private fun isOpen(level: ServerLevel, feet: BlockPos): Boolean {
        if (feet.y <= level.minBuildHeight + 1) return false
        if (feet.y + CLEAR_HEIGHT >= level.maxBuildHeight) return false

        val ground = feet.below()
        if (!level.getBlockState(ground).isFaceSturdy(level, ground, Direction.UP)) return false

        val box = AABB(
            feet.x.toDouble(), feet.y.toDouble(), feet.z.toDouble(),
            feet.x + 1.0, feet.y + CLEAR_HEIGHT.toDouble(), feet.z + 1.0
        )
        for (pos in BlockPos.betweenClosed(
            Math.floor(box.minX).toInt(), Math.floor(box.minY).toInt(), Math.floor(box.minZ).toInt(),
            Math.ceil(box.maxX).toInt() - 1, Math.ceil(box.maxY).toInt() - 1, Math.ceil(box.maxZ).toInt() - 1
        )) {
            val state = level.getBlockState(pos)
            if (!state.fluidState.isEmpty) return false
            if (!state.getCollisionShape(level, pos).isEmpty) return false
        }
        return true
    }

    /**
     * OBB scan for a ship: a clear box of [sizeX]×[sizeY]×[sizeZ] (no blocks, fluid, ships or bodies).
     * At each x/z the box first tries [sourceBaseY], then the nearest clear Y in the valid band.
     * The first x/z is the exact scaled ship centre. Returns the box centre, or null after [MAX_TRIES] tries.
     */
    fun findShipLanding(
        target: ServerLevel,
        approxX: Int,
        approxZ: Int,
        sizeX: Double,
        sizeY: Double,
        sizeZ: Double,
        sourceBaseY: Double,
        searchRadius: Int = 64,
    ): Vec3? {
        val rand = target.random
        val hx = sizeX * 0.5
        val hz = sizeZ * 0.5

        // The heightmap of a ceiling dim (Nether) gives the bedrock roof, so the ship must fit between the bedrock layers.
        val (lo, hi) = if (target.dimensionType().hasCeiling()) {
            val ceilTop = target.minBuildHeight + target.dimensionType().logicalHeight() - SHIP_CEILING_MARGIN
            (target.minBuildHeight + SHIP_FLOOR_MARGIN) to (ceilTop - Math.ceil(sizeY).toInt())
        } else {
            (target.minBuildHeight + 2) to (Math.ceil(target.maxBuildHeight - 1 - sizeY).toInt() - 1)
        }
        val baseYs = landingBaseYs(Math.floor(sourceBaseY).toInt(), lo, hi, LANDING_Y_STRIDE, LANDING_Y_MAX_STEPS)
        val scan = AABBd()

        repeat(MAX_TRIES) { attempt ->
            val x = if (attempt == 0) approxX
                else approxX + rand.nextInt(searchRadius * 2 + 1) - searchRadius
            val z = if (attempt == 0) approxZ
                else approxZ + rand.nextInt(searchRadius * 2 + 1) - searchRadius
            val cx = x + 0.5
            val cz = z + 0.5
            // The base heights overlap, so each block layer of this footprint is read at most one time.
            val layers = FootprintLayers(target, cx - hx, cz - hz, cx + hx, cz + hz, lo, hi - lo + Math.ceil(sizeY).toInt() + 2)
            for (baseY in baseYs) {
                val test = AABB(cx - hx, baseY.toDouble(), cz - hz, cx + hx, baseY + sizeY, cz + hz)
                // Blocks first: the layer memo is cheap, and the VS queries allocate.
                if (layers.clear(baseY, Math.ceil(test.maxY).toInt() - 1) && !bodiesOverlap(target, test, scan)) {
                    return Vec3(cx, baseY + sizeY * 0.5, cz)
                }
            }
        }
        return null
    }

    /** True if a VS ship or body in [level] meets [box]. VS world AABB max is already exclusive. */
    private fun bodiesOverlap(level: ServerLevel, box: AABB, scan: AABBd): Boolean {
        scan.setMin(box.minX, box.minY, box.minZ).setMax(box.maxX, box.maxY, box.maxZ)
        val world = level.shipObjectWorld
        val dimId = level.dimensionId
        return world.allShips.getIntersecting(scan, dimId).any() ||
            world.allBodies.getIntersecting(scan, dimId).any()
    }

    /** [boxClear] for boxes of one x/z footprint at many heights; a layer outside the memo band is read each time. */
    @Suppress("LongParameterList") // A footprint, unboxed, and the memo band.
    private class FootprintLayers(
        private val level: ServerLevel, minX: Double, minZ: Double, maxX: Double, maxZ: Double,
        private val loY: Int, layers: Int,
    ) {
        // The same block range as BlockPos.betweenClosed, which takes the smaller end first.
        private val x0 = minOf(Math.floor(minX).toInt(), Math.ceil(maxX).toInt() - 1)
        private val x1 = maxOf(Math.floor(minX).toInt(), Math.ceil(maxX).toInt() - 1)
        private val z0 = minOf(Math.floor(minZ).toInt(), Math.ceil(maxZ).toInt() - 1)
        private val z1 = maxOf(Math.floor(minZ).toInt(), Math.ceil(maxZ).toInt() - 1)
        private val state = ByteArray(maxOf(0, layers))
        private val pos = BlockPos.MutableBlockPos()
        private var loaded = false

        fun clear(minY: Int, maxY: Int): Boolean {
            for (y in minOf(minY, maxY)..maxOf(minY, maxY)) if (!layerClear(y)) return false
            return true
        }

        private fun layerClear(y: Int): Boolean {
            val i = y - loY
            val known = if (i in state.indices) state[i] else UNREAD
            if (known != UNREAD) return known == CLEAR
            if (!loaded) {
                // One fetch for each chunk column, not for each block.
                for (cx in (x0 shr 4)..(x1 shr 4)) for (cz in (z0 shr 4)..(z1 shr 4)) level.getChunk(cx, cz)
                loaded = true
            }
            var clear = true
            scan@ for (z in z0..z1) for (x in x0..x1) {
                val blockState = level.getBlockState(pos.set(x, y, z))
                if (!blockState.fluidState.isEmpty || !blockState.getCollisionShape(level, pos).isEmpty) {
                    clear = false
                    break@scan
                }
            }
            if (i in state.indices) state[i] = if (clear) CLEAR else BLOCKED
            return clear
        }

        private companion object {
            const val UNREAD: Byte = 0
            const val CLEAR: Byte = 1
            const val BLOCKED: Byte = 2
        }
    }

    /** Teleports [entity] to exact world coords in [target] (cross-dimension if needed). [yaw] applies to players only. */
    fun teleportTo(
        entity: Entity, target: ServerLevel, x: Double, y: Double, z: Double, yaw: Float = entity.yRot,
    ): Boolean = teleportToEntity(entity, target, x, y, z, yaw) != null

    /** Like [teleportTo], but returns the entity that now lives in [target]: the same object for players, a copy for mobs. */
    fun teleportToEntity(
        entity: Entity, target: ServerLevel, x: Double, y: Double, z: Double, yaw: Float = entity.yRot,
    ): Entity? =
        when (entity) {
            is ServerPlayer -> {
                entity.teleportTo(target, x, y, z, yaw, entity.xRot)
                entity
            }
            else -> moveAcrossDimensions(entity, target, x, y, z)
        }

    /**
     * Moves a non-player [entity] to exact coords in [target], keeping UUID and NBT.
     * Vanilla changeDimension returns null for a non-player that goes to a custom dim (no portal entry point).
     */
    fun moveAcrossDimensions(entity: Entity, target: ServerLevel, x: Double, y: Double, z: Double): Entity? {
        if (entity.level() == target) {
            entity.teleportTo(x, y, z)
            return entity
        }
        val source = entity.level() as? ServerLevel ?: return null
        entity.unRide()
        val copy = entity.type.create(target) ?: return null
        copy.restoreFrom(entity)
        copy.moveTo(x, y, z, entity.yRot, entity.xRot)
        copy.deltaMovement = Vec3.ZERO
        target.addDuringTeleport(copy)
        entity.setRemoved(Entity.RemovalReason.CHANGED_DIMENSION)
        source.resetEmptyTime()
        target.resetEmptyTime()
        return copy
    }

    /** Teleports [entity] into [target] at [pos]. Returns false if it could not be moved. */
    fun teleport(entity: Entity, target: ServerLevel, pos: BlockPos): Boolean {
        val x = pos.x + 0.5
        val y = pos.y.toDouble()
        val z = pos.z + 0.5
        return when (entity) {
            is ServerPlayer -> {
                entity.teleportTo(target, x, y, z, entity.yRot, entity.xRot)
                true
            }
            else -> entity.changeDimension(target) != null
        }
    }
}
