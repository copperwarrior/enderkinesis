package org.shipwrights.enderkinesis.dimension

import dev.architectury.networking.NetworkManager
import dev.architectury.registry.registries.RegistrySupplier
import io.netty.buffer.Unpooled
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.entity.item.ItemEntity
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.entity.EntityTypeTest
import net.minecraft.world.phys.AABB
import org.joml.Vector3d
import org.shipwrights.enderkinesis.EnderkinesisMod
import org.shipwrights.enderkinesis.registry.EKItems
import org.valkyrienskies.core.api.ships.Ship
import org.valkyrienskies.mod.common.getShipsIntersecting
import java.util.function.Predicate
import kotlin.math.floor

/** What a popped tear drops. One constant, so a shard item can replace it. */
internal val TEAR_DROP_ITEM: RegistrySupplier<Item> = EKItems.CREPUSCULITE

/** A player farther than this from every region origin gets a region of its own. */
private const val TEAR_COVER_RADIUS = 2.0 * TEAR_BOUND
private const val MAX_SHIPS = 32
private const val MAX_ENTITIES = 64

private val LIVING: EntityTypeTest<net.minecraft.world.entity.Entity, LivingEntity> =
    EntityTypeTest.forClass(LivingEntity::class.java)
private val CAN_POP: Predicate<LivingEntity> = Predicate { it.isAlive && !it.isSpectator }

/**
 * Runs the Lantern Rise tears on the server: one plan per group of Abyss players, the pops, and the drops.
 * Server thread only. A tear pops on any solid block in the world or on a ship, and on any living entity.
 */
internal object YgannTearServer {

    /** S2C: VarLong event start tick, VarInt region, VarInt tear, VarLong pop game tick. */
    val POP_PACKET: ResourceLocation = EnderkinesisMod.id("ygann_sea_event/tear_pop")

    private val plans = Array(TEAR_REGIONS_MAX) { TearPlan() }
    private var regions = 0
    private var seed = 0L
    var startTick = Long.MIN_VALUE
        private set
    private val placement = SeaEventPlacement()
    private val state = TearState()
    private val ships = ArrayList<Ship>(MAX_SHIPS)
    private val entities = ArrayList<LivingEntity>(MAX_ENTITIES)
    private val cursor = BlockPos.MutableBlockPos()
    private val shipPoint = Vector3d()

    val running: Boolean get() = startTick != Long.MIN_VALUE

    /** The first region goes ahead of [first] (the player who forced the event), then one per uncovered player. */
    fun start(level: ServerLevel, seed: Long, startTick: Long, first: ServerPlayer?) {
        this.seed = seed
        this.startTick = startTick
        regions = 0
        for (plan in plans) plan.clear()
        if (first != null && first.level() == level) addRegion(level, first, 0.0)
        coverPlayers(level, 0.0)
    }

    fun stop() {
        startTick = Long.MIN_VALUE
        regions = 0
    }

    /** True when a region was added, so the players must get the new state. */
    fun tick(level: ServerLevel, now: Long): Boolean {
        if (!running) return false
        val event = YgannSeaEvent.LANTERN_RISE
        val elapsed = (now - startTick) / TICKS_PER_SEC
        val phase = elapsed / event.durationSec
        if (phase < 0.0 || phase >= 1.0) return false
        val added = coverPlayers(level, phase)
        // One box per region: regions lie far apart, and a union box would let one region fill the caps.
        for (r in 0 until regions) {
            if (gatherTargets(level, plans[r], phase, elapsed)) popTouching(level, r, phase, elapsed, now)
            ships.clear()
        }
        return added
    }

    /** Region count, then per region origin, axis, seed and the popped bits. */
    fun write(buf: FriendlyByteBuf) {
        buf.writeVarInt(if (running) regions else 0)
        if (!running) return
        for (r in 0 until regions) {
            val plan = plans[r]
            buf.writeDouble(plan.originX)
            buf.writeDouble(plan.originZ)
            buf.writeDouble(plan.axisX)
            buf.writeDouble(plan.axisZ)
            buf.writeLong(plan.seed)
            for (w in plan.popped) buf.writeLong(w)
        }
    }

    private fun coverPlayers(level: ServerLevel, phase: Double): Boolean {
        var added = false
        for (player in level.players()) {
            if (regions == TEAR_REGIONS_MAX) break
            if (player.isSpectator || covered(player)) continue
            addRegion(level, player, phase)
            added = true
        }
        return added
    }

    private fun covered(player: ServerPlayer): Boolean {
        for (r in 0 until regions) {
            val dx = player.x - plans[r].originX
            val dz = player.z - plans[r].originZ
            if (dx * dx + dz * dz <= TEAR_COVER_RADIUS * TEAR_COVER_RADIUS) return true
        }
        return false
    }

    /** A region added mid-event hides the tears that left before now, so none appear in mid-air. */
    private fun addRegion(level: ServerLevel, player: ServerPlayer, phase: Double) {
        placement.place(YgannSeaEvent.LANTERN_RISE, player.x, player.z, player.yRot)
        val plan = plans[regions]
        plan.build(
            tearRegionSeed(seed, regions), placement.originX, placement.originZ,
            placement.axisX, placement.axisZ, ygannSeaWorldY(level.minBuildHeight),
        )
        for (i in 0 until plan.count) if (plan.releasePhase(i) < phase) plan.pop(i)
        regions++
    }

    /** One ship query over the box of the region's tears above the sea. False when none is out. */
    private fun gatherTargets(level: ServerLevel, plan: TearPlan, phase: Double, elapsed: Double): Boolean {
        var minX = Double.POSITIVE_INFINITY
        var minY = Double.POSITIVE_INFINITY
        var minZ = Double.POSITIVE_INFINITY
        var maxX = Double.NEGATIVE_INFINITY
        var maxY = Double.NEGATIVE_INFINITY
        var maxZ = Double.NEGATIVE_INFINITY
        for (i in 0 until plan.count) {
            if (plan.isPopped(i) || !plan.state(i, phase, elapsed, state) || state.y < plan.seaY) continue
            minX = minOf(minX, state.x)
            minY = minOf(minY, state.y)
            minZ = minOf(minZ, state.z)
            maxX = maxOf(maxX, state.x)
            maxY = maxOf(maxY, state.y)
            maxZ = maxOf(maxZ, state.z)
        }
        if (minX > maxX) return false
        val m = TEAR_HIT_RADIUS + 1.0
        val box = AABB(minX - m, minY - m, minZ - m, maxX + m, maxY + m, maxZ + m)
        for (ship in level.getShipsIntersecting(box)) {
            if (ships.size == MAX_SHIPS) break
            ships.add(ship)
        }
        return true
    }

    private fun popTouching(level: ServerLevel, r: Int, phase: Double, elapsed: Double, now: Long) {
        val plan = plans[r]
        for (i in 0 until plan.count) {
            if (plan.isPopped(i) || !plan.state(i, phase, elapsed, state) || state.y < plan.seaY) continue
            if (!touchEntity(level) && !touchWorldBlock(level) && !touchShipBlock(level)) continue
            plan.pop(i)
            sendPop(level, r, i, now)
        }
    }

    // A box for each tear: the region box spans ~1000 blocks, so one query walks thousands of empty columns each tick.
    private fun touchEntity(level: ServerLevel): Boolean {
        val r = TEAR_HIT_RADIUS
        entities.clear()
        level.getEntities(
            LIVING, AABB(state.x - r, state.y - r, state.z - r, state.x + r, state.y + r, state.z + r),
            CAN_POP, entities, MAX_ENTITIES,
        )
        for (k in entities.indices) {
            val b = entities[k].boundingBox
            if (tearTouchesBox(state.x, state.y, state.z, TEAR_HIT_RADIUS, b.minX, b.minY, b.minZ, b.maxX, b.maxY, b.maxZ)) {
                drop(level, state.x, state.y, state.z)
                return true
            }
        }
        return false
    }

    /** A rising tear meets a block with its top, so only the block at the top of the core is tested. */
    private fun touchWorldBlock(level: ServerLevel): Boolean {
        val tipY = state.y + TEAR_HIT_RADIUS
        if (tipY < level.minBuildHeight || tipY >= level.maxBuildHeight) return false
        if (!solidAt(level, state.x, tipY, state.z, needLoaded = true)) return false
        drop(level, state.x, state.y, state.z)
        return true
    }

    private fun touchShipBlock(level: ServerLevel): Boolean {
        val tipY = state.y + TEAR_HIT_RADIUS
        for (k in ships.indices) {
            val ship = ships[k]
            if (!ship.worldAABB.containsPoint(state.x, tipY, state.z)) continue
            val toShip = ship.transform.worldToShip
            toShip.transformPosition(state.x, tipY, state.z, shipPoint)
            if (!solidAt(level, shipPoint.x, shipPoint.y, shipPoint.z, needLoaded = false)) continue
            // In shipyard space, so VS2 carries the drop with the ship.
            toShip.transformPosition(state.x, state.y, state.z, shipPoint)
            drop(level, shipPoint.x, shipPoint.y, shipPoint.z)
            return true
        }
        return false
    }

    /** [needLoaded]: a world point in an unloaded chunk counts as open, so the test never loads a chunk. */
    private fun solidAt(level: ServerLevel, x: Double, y: Double, z: Double, needLoaded: Boolean): Boolean {
        cursor.set(floor(x).toInt(), floor(y).toInt(), floor(z).toInt())
        if (needLoaded && !level.isLoaded(cursor)) return false
        val shape = level.getBlockState(cursor).getCollisionShape(level, cursor)
        if (shape.isEmpty) return false
        val lx = x - cursor.x
        val ly = y - cursor.y
        val lz = z - cursor.z
        return lx >= shape.min(Direction.Axis.X) && lx <= shape.max(Direction.Axis.X) &&
            ly >= shape.min(Direction.Axis.Y) && ly <= shape.max(Direction.Axis.Y) &&
            lz >= shape.min(Direction.Axis.Z) && lz <= shape.max(Direction.Axis.Z)
    }

    private fun drop(level: ServerLevel, x: Double, y: Double, z: Double) {
        val item = ItemEntity(level, x, y, z, ItemStack(TEAR_DROP_ITEM.get()))
        item.setDeltaMovement(0.0, 0.0, 0.0)
        level.addFreshEntity(item)
    }

    private fun sendPop(level: ServerLevel, region: Int, tear: Int, now: Long) {
        for (player in level.players()) {
            val buf = FriendlyByteBuf(Unpooled.buffer())
            buf.writeVarLong(startTick)
            buf.writeVarInt(region)
            buf.writeVarInt(tear)
            buf.writeVarLong(now)
            NetworkManager.sendToPlayer(player, POP_PACKET, buf)
        }
    }
}
