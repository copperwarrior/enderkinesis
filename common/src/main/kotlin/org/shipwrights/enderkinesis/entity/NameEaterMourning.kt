@file:OptIn(GameTickOnly::class)

package org.shipwrights.enderkinesis.entity

import java.util.EnumSet
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import net.minecraft.core.BlockPos
import net.minecraft.nbt.CompoundTag
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.entity.ai.goal.Goal
import org.joml.Vector3d
import org.shipwrights.enderkinesis.body.NO_SHIP
import org.shipwrights.enderkinesis.registry.EKEntities
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.shipObjectWorld

/**
 * A Name Eater's part in a village mourning: the death spot ([shipId]'s shipyard, or the world for [NO_SHIP]), its
 * place [slot] of [count] on the circle, the game tick by which it must arrive, and the tick the prayer ends.
 */
internal class NameEaterMourning(
    val shipId: Long, val centre: BlockPos, val slot: Int, val count: Int, val reachBy: Long, val endAt: Long,
) {
    var arrived = false

    fun save(): CompoundTag = CompoundTag().apply {
        putLong("Ship", shipId)
        putLong("Centre", centre.asLong())
        putInt("Slot", slot)
        putInt("Count", count)
        putLong("ReachBy", reachBy)
        putLong("EndAt", endAt)
        putBoolean("Arrived", arrived)
    }

    /** The circle radius for [count] mourners, [MOURN_SPACING] blocks apart, within [MOURN_MIN_RADIUS]..[MOURN_MAX_RADIUS]. */
    val radius: Double get() = (count * MOURN_SPACING / (2.0 * PI)).coerceIn(MOURN_MIN_RADIUS, MOURN_MAX_RADIUS)

    companion object {
        fun load(tag: CompoundTag): NameEaterMourning = NameEaterMourning(
            tag.getLong("Ship"), BlockPos.of(tag.getLong("Centre")), tag.getInt("Slot"), tag.getInt("Count").coerceAtLeast(1),
            tag.getLong("ReachBy"), tag.getLong("EndAt"),
        ).also { it.arrived = tag.getBoolean("Arrived") }
    }
}

/** Calls every other loaded, living Name Eater of this one's village to pray in a circle round the spot where it died. */
internal fun NameEaterEntity.gatherMourners(level: ServerLevel) {
    val village = level.nameEaterVillage(homeShipId) ?: return
    val ship = deckShip()
    // The feet cell, in the frame of the deck it died on, so a drifting ship keeps the spot.
    val centre = if (ship == null) {
        blockPosition()
    } else {
        val local = ship.transform.worldToShip.transformPosition(Vector3d(x, y, z))
        BlockPos.containing(local.x, local.y, local.z)
    }
    val mourners = level.getEntities(EKEntities.NAME_EATER.get()) {
        it !== this && it.isAlive && level.nameEaterVillage(it.homeShipId) === village
    }.sortedBy { it.uuid }
    val now = level.gameTime
    for ((i, m) in mourners.withIndex()) {
        m.mourning = NameEaterMourning(ship?.id ?: NO_SHIP, centre, i, mourners.size, now + MOURN_REACH_TICKS, now + MOURN_REACH_TICKS + MOURN_PRAY_TICKS)
    }
}

/**
 * Walks to this Name Eater's place on the mourning circle once it stands on the death spot's deck ([NameEaterTravelGoal]
 * crosses the chains), then faces the spot and prays until the mourning ends. An unreachable place or a late arrival
 * ends its part.
 */
internal class NameEaterMournGoal(private val eater: NameEaterEntity) : Goal() {
    private val spot = BlockPos.MutableBlockPos()
    private val cursor = BlockPos.MutableBlockPos()
    private val local = Vector3d()
    private var repaths = 0
    private var blocked = false

    init {
        flags = EnumSet.of(Flag.MOVE, Flag.LOOK, Flag.JUMP)
    }

    override fun canUse(): Boolean {
        val level = eater.level() as? ServerLevel ?: return false
        val m = eater.mourning ?: return false
        val now = level.gameTime
        if (now >= m.endAt || (!m.arrived && now > m.reachBy)) {
            eater.mourning = null
            return false
        }
        if (eater.chainWalk.active || eater.currentShipId() != m.shipId) return false
        if (!placeSpot(level, m)) {
            eater.mourning = null
            return false
        }
        return true
    }

    override fun start() {
        repaths = 0
        blocked = false
    }

    override fun canContinueToUse(): Boolean {
        val m = eater.mourning ?: return false
        return !blocked && (eater.level().gameTime < m.endAt || eater.action != NameEaterEntity.Action.NONE)
    }

    override fun requiresUpdateEveryTick(): Boolean = true

    override fun tick() {
        val level = eater.level() as? ServerLevel ?: return
        val m = eater.mourning ?: return
        if (m.arrived) {
            faceCentre(level, m)
            if (eater.action == NameEaterEntity.Action.NONE && level.gameTime < m.endAt - NameEaterEntity.PRAY_CLIP_TICKS) {
                eater.startPray(eater.prayHoldFor((m.endAt - level.gameTime).toInt()))
            }
            return
        }
        if (level.gameTime > m.reachBy) {
            blocked = true
            return
        }
        if (atSpot(level, m)) {
            eater.navigation.stop()
            m.arrived = true
            return
        }
        if (eater.navigation.isDone) {
            if (++repaths > MAX_REPATHS) {
                blocked = true
                return
            }
            val path = eater.navigation.createPath(spot, 0)
            if (path == null || !eater.navigation.moveTo(path, NameEaterEntity.STROLL_SPEED)) blocked = true
        }
    }

    override fun stop() {
        eater.navigation.stop()
        val m = eater.mourning ?: return
        if (blocked || eater.level().gameTime >= m.endAt) eater.mourning = null
    }

    /** The floor cell of this mourner's place on the circle, pulled in when the place has no floor. */
    private fun placeSpot(level: ServerLevel, m: NameEaterMourning): Boolean {
        val angle = 2.0 * PI * m.slot / m.count
        var r = m.radius
        while (r >= 1.0) {
            val x = Math.floor(m.centre.x + 0.5 + r * cos(angle)).toInt()
            val z = Math.floor(m.centre.z + 0.5 + r * sin(angle)).toInt()
            val feet = level.nearestFloorFeetY(x, m.centre.y, z, RISE, HEADROOM, cursor)
            if (feet != Int.MIN_VALUE) {
                spot.set(x, feet, z)
                return true
            }
            r -= 1.0
        }
        return false
    }

    /** Eater position in the spot's frame, in [local]. */
    private fun localPos(level: ServerLevel, m: NameEaterMourning): Boolean {
        local.set(eater.x, eater.y, eater.z)
        if (m.shipId == NO_SHIP) return true
        val ship = level.shipObjectWorld.loadedShips.getById(m.shipId) ?: return false
        ship.transform.worldToShip.transformPosition(local)
        return true
    }

    private fun atSpot(level: ServerLevel, m: NameEaterMourning): Boolean {
        if (!localPos(level, m)) return false
        val dx = local.x - (spot.x + HALF)
        val dz = local.z - (spot.z + HALF)
        return dx * dx + dz * dz <= ARRIVE_SQR && Math.abs(local.y - spot.y) <= ARRIVE_RISE
    }

    // Recomputed each tick in the world, so a turning ship keeps the mourner facing the spot.
    private fun faceCentre(level: ServerLevel, m: NameEaterMourning) {
        local.set(m.centre.x + HALF, m.centre.y.toDouble(), m.centre.z + HALF)
        if (m.shipId != NO_SHIP) {
            val ship = level.shipObjectWorld.loadedShips.getById(m.shipId) ?: return
            ship.transform.shipToWorld.transformPosition(local)
        }
        val dx = local.x - eater.x
        val dz = local.z - eater.z
        if (dx * dx + dz * dz < MIN_FACE_SQR) return
        eater.yRot = (Math.toDegrees(atan2(dz, dx)) - QUARTER_TURN).toFloat()
    }

    private companion object {
        const val RISE = 2
        const val HALF = 0.5
        const val ARRIVE_SQR = 0.8 * 0.8
        const val ARRIVE_RISE = 1.5
        const val MAX_REPATHS = 5
        const val MIN_FACE_SQR = 1.0e-4
        const val QUARTER_TURN = 90.0
    }
}

/** Time to reach the circle, chain walks included. */
internal const val MOURN_REACH_TICKS = 2 * 60 * 20

/** The prayer after the reach time; as long as a temple visit. */
internal const val MOURN_PRAY_TICKS = 60 * 20

private const val MOURN_SPACING = 1.5
private const val MOURN_MIN_RADIUS = 2.0
private const val MOURN_MAX_RADIUS = 6.0
