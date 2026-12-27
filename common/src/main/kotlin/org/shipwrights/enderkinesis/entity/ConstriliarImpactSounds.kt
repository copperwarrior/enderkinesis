package org.shipwrights.enderkinesis.entity

import net.minecraft.core.BlockPos
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.server.level.ServerLevel
import net.minecraft.sounds.SoundSource
import org.shipwrights.enderkinesis.registry.EKSounds
import org.joml.Vector3d
import org.joml.Vector3dc
import org.shipwrights.enderkinesis.util.onServerLevelPostTick
import org.valkyrienskies.core.api.physics.CollisionSummarySubscription
import org.valkyrienskies.mod.api.vsApi
import org.valkyrienskies.mod.common.dimensionId
import org.valkyrienskies.mod.common.shipObjectWorld
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.function.BiFunction
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.core.api.util.PhysTickOnly
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.world.PhysLevel
import org.slf4j.LoggerFactory

@OptIn(GameTickOnly::class, PhysTickOnly::class, VsBeta::class)
object ConstriliarImpactSounds {

    /** Dimension id → (body ship id → walker). Written on the server thread, read on the physics thread. */
    private val bodies = ConcurrentHashMap<String, ConcurrentHashMap<Long, ConstriliarEntity>>()

    private val LOG = LoggerFactory.getLogger("enderkinesis/constriliar-impact")

    /** The open summaries of one physics level; [summaries] is null when the backend has none. */
    private class Reader(val level: PhysLevel, val summaries: CollisionSummarySubscription?)

    /** Dimension id → reader. Physics thread, except for [clearSession]. */
    private val readers = ConcurrentHashMap<String, Reader>()

    /** One frame's hardest contact of a walker body: VS2 closing speed, world point and the other body. */
    private class Hit(val speed: Double, val x: Double, val y: Double, val z: Double, val other: Long)

    /** Dimension id → (body ship id → hardest hit). Written on the physics thread, drained on the server. */
    private val pending = ConcurrentHashMap<String, ConcurrentHashMap<Long, Hit>>()
    private val harder = BiFunction<Hit, Hit, Hit> { a, b -> if (b.speed > a.speed) b else a }

    /** Server thread only. */
    private val lastSoundAt = HashMap<Long, Long>()

    @Volatile private var registered = false

    fun register() {
        if (registered) return
        registered = true
        vsApi.physTickEvent.on { event, _ -> readImpacts(event.world) }
        onServerLevelPostTick(::drain)
    }

    fun track(dimensionId: String, shipId: Long, walker: ConstriliarEntity) {
        bodies.computeIfAbsent(dimensionId) { ConcurrentHashMap() }[shipId] = walker
    }

    /** The walker whose body is ship [shipId], or null. Server thread. */
    fun walkerOf(dimensionId: String, shipId: Long): ConstriliarEntity? = bodies[dimensionId]?.get(shipId)

    fun untrack(dimensionId: String, shipId: Long) {
        bodies[dimensionId]?.remove(shipId)
        lastSoundAt.remove(shipId)
    }

    /** Runs before the solve, so it reads the summaries of the tick before. */
    private fun readImpacts(level: PhysLevel) {
        val dim = level.dimension
        val walkers = bodies[dim]
        if (walkers.isNullOrEmpty()) {
            // An open subscription makes the backend record contacts each tick.
            val idle = readers.remove(dim) ?: return
            if (idle.level === level) idle.summaries?.close()
            return
        }
        var reader = readers[dim]
        if (reader == null || reader.level !== level) {
            reader = Reader(level, subscribe(level))
            readers[dim] = reader
        }
        val collisions = reader.summaries?.read()?.collisions ?: return
        for (i in collisions.indices) {
            val c = collisions[i]
            val speed = impactSpeed(c.peakClosingSpeed, c.impulse)
            // Resting contacts are in every frame: the speed gate goes before the map reads.
            if (speed < MIN_SPEED) continue
            if (walkers.containsKey(c.body0)) addHit(dim, c.body0, speed, c.point, c.body1)
            if (walkers.containsKey(c.body1)) addHit(dim, c.body1, speed, c.point, c.body0)
        }
    }

    private fun subscribe(level: PhysLevel): CollisionSummarySubscription? = try {
        level.subscribeCollisionSummaries(MAX_RECORDS)
    } catch (e: UnsupportedOperationException) {
        LOG.warn("No Constriliar impact sounds in {}: {}", level.dimension, e.message)
        null
    }

    private fun addHit(dim: String, shipId: Long, speed: Double, p: Vector3dc, other: Long) {
        pending.computeIfAbsent(dim) { ConcurrentHashMap() }
            .merge(shipId, Hit(speed, p.x(), p.y(), p.z(), other), harder)
    }

    private fun drain(level: ServerLevel) {
        val hits = pending[level.dimensionId] ?: return
        if (hits.isEmpty()) return
        val walkers = bodies[level.dimensionId]
        val now = level.gameTime
        val it = hits.entries.iterator()
        while (it.hasNext()) {
            val (shipId, hit) = it.next()
            it.remove()
            val speed = hit.speed
            val walker = walkers?.get(shipId) ?: continue
            if (walker.isRemoved) continue
            if (now - (lastSoundAt[shipId] ?: Long.MIN_VALUE / 2) < COOLDOWN_TICKS) {
                if (ConstriliarMoveLog.ENABLED) ConstriliarMoveLog.bump(walker, speed, "cooldown ${where(level, shipId, hit)}")
                continue
            }
            lastSoundAt[shipId] = now
            val plate = walker.bodyBlockState().soundType
            level.playSound(
                null, hit.x, hit.y, hit.z, plate.hitSound, SoundSource.NEUTRAL,
                plate.volume * impactVolume(speed), plate.pitch,
            )
            val voiced = speed >= VOICE_SPEED && !walker.landSoundNear(now, LAND_OVERLAP_TICKS)
            if (ConstriliarMoveLog.ENABLED) {
                ConstriliarMoveLog.bump(walker, speed, "${if (voiced) "plate+voice" else "plate"} ${where(level, shipId, hit)}")
            }
            if (!voiced) continue
            val voice = if (speed >= HEAVY_SPEED) EKSounds.CONSTRILIAR_IMPACT_HEAVY else EKSounds.CONSTRILIAR_IMPACT
            walker.impactVoice(voice.get())
        }
    }

    /** The walker block that took [hit] and the body it met, for the bump log. */
    private fun where(level: ServerLevel, shipId: Long, hit: Hit): String {
        val other = level.shipObjectWorld.allShips.getById(hit.other)
        val against = if (other == null) "body ${hit.other} (terrain or a non-ship body)" else "ship ${hit.other} ${other.slug}"
        val ship = level.shipObjectWorld.allShips.getById(shipId) ?: return "against $against"
        // VS2 puts the point on either surface: step it toward the centre of mass until it meets a block.
        val local = ship.transform.worldToShip.transformPosition(Vector3d(hit.x, hit.y, hit.z))
        val com = ship.inertiaData.centerOfMass
        // Body axes from the centre of mass: +y is the top, so a ceiling scrape and a side scrape read apart.
        val rel = String.format(Locale.ROOT, "rel=(%.1f,%.1f,%.1f)", local.x - com.x(), local.y - com.y(), local.z - com.z())
        val touched = BuiltInRegistries.BLOCK.getKey(level.getBlockState(BlockPos.containing(hit.x, hit.y, hit.z)).block).path
        val step = Vector3d(com).sub(local)
        if (step.lengthSquared() > 1.0e-8) step.normalize(WHERE_STEP)
        val cell = BlockPos.MutableBlockPos()
        repeat(WHERE_STEPS) {
            cell.set(local.x, local.y, local.z)
            val state = level.getBlockState(cell)
            if (!state.isAir) return "at ${BuiltInRegistries.BLOCK.getKey(state.block).path} " +
                "${state.values.entries.joinToString(",") { e -> "${e.key.name}=${e.value}" }} against $against $rel world=$touched"
            local.add(step)
        }
        return "at ? against $against $rel world=$touched"
    }

    /** In singleplayer the JVM lives across worlds, and VS2 ids start again in each save. */
    fun clearSession() {
        bodies.clear()
        // The physics levels are gone at this point: drop the subscriptions, do not close them.
        readers.clear()
        pending.clear()
        lastSoundAt.clear()
    }

    /** The speed VS2 measured before the solve, or 0 for a near miss: a pair that did not touch has no reaction. */
    internal fun impactSpeed(closingSpeed: Double, impulse: Vector3dc): Double =
        if (impulse.lengthSquared() > 0.0) closingSpeed else 0.0

    internal fun impactVolume(speed: Double): Float {
        val strength = ((speed - MIN_SPEED) / (FULL_SPEED - MIN_SPEED)).coerceIn(0.0, 1.0).toFloat()
        return MIN_VOLUME + (MAX_VOLUME - MIN_VOLUME) * strength
    }

    /** A limit for the whole physics level. VS2 keeps the fastest approaches when there are more. */
    private const val MAX_RECORDS = 256

    private const val WHERE_STEP = 0.1
    private const val WHERE_STEPS = 6

    /** Closing speeds in m/s. Below the minimum is a rest contact; light hits play only the plate. */
    internal const val MIN_SPEED = 1.0
    private const val VOICE_SPEED = 4.0
    private const val HEAVY_SPEED = 8.0
    private const val FULL_SPEED = 8.0
    private const val MIN_VOLUME = 0.3f
    private const val MAX_VOLUME = 1.0f
    private const val COOLDOWN_TICKS = 10L
    private const val LAND_OVERLAP_TICKS = 10L
}
