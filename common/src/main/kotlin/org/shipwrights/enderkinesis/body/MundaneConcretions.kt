package org.shipwrights.enderkinesis.body

import com.mojang.logging.LogUtils
import dev.architectury.event.events.common.ChunkEvent
import dev.architectury.event.events.common.LifecycleEvent
import dev.architectury.event.events.common.PlayerEvent
import dev.architectury.networking.NetworkManager
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import net.minecraft.core.BlockPos
import net.minecraft.core.registries.Registries
import net.minecraft.resources.ResourceKey
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.tags.TagKey
import net.minecraft.util.Mth
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.chunk.ChunkStatus
import org.joml.Matrix3d
import org.joml.Quaterniond
import org.joml.Quaterniondc
import org.joml.Vector3d
import org.joml.Vector3dc
import org.joml.primitives.AABBd
import org.shipwrights.enderkinesis.dimension.bodyKillY
import org.shipwrights.enderkinesis.dimension.isBelowKillPlane
import org.shipwrights.enderkinesis.physics.ConcretionLift
import org.shipwrights.enderkinesis.teleport.DimensionJump
import org.shipwrights.enderkinesis.teleport.DimensionJumpListener
import org.shipwrights.enderkinesis.util.RestoredBodies
import org.shipwrights.enderkinesis.util.SavedJoints
import org.shipwrights.enderkinesis.util.onServerLevelPostTick
import org.shipwrights.enderkinesis.util.staticDebug // STATIC-DEBUG: strip
import org.shipwrights.enderkinesis.util.TICKS_PER_SECOND
import org.shipwrights.enderkinesis.util.ShipMoves
import org.shipwrights.enderkinesis.util.hitboxMass
import org.shipwrights.enderkinesis.util.retireJoint
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.bodies.ServerBaseVsBody
import org.valkyrienskies.core.api.bodies.VsBodyCreateData
import org.valkyrienskies.core.api.ships.Ship
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.core.internal.joints.VSFixedJoint
import org.valkyrienskies.core.internal.joints.VSJointMaxForceTorque
import org.valkyrienskies.core.internal.joints.VSJointPose
import org.valkyrienskies.mod.common.ValkyrienSkiesMod
import org.valkyrienskies.mod.common.dimensionId
import org.valkyrienskies.mod.common.executeOrSchedule
import org.valkyrienskies.mod.common.getShipsIntersecting
import org.valkyrienskies.mod.common.shipObjectWorld
import org.valkyrienskies.mod.common.vsCore

/**
 * Mundane Stone concretions: one standalone VS body each, as the Orb of Potential and the Ga'Mylan cage.
 * In world stone the body is static; in ship stone a fixed joint holds it to the ship; with no host stone it is free.
 */
@OptIn(GameTickOnly::class, VsBeta::class)
object MundaneConcretions {
    private val LOG = LogUtils.getLogger()

    val HOSTS: TagKey<Block> = TagKey.create(Registries.BLOCK, ResourceLocation("enderkinesis", "mundane_concretion_hosts"))

    /** Worldgen can queue many spawns in one tick; the rest wait for the next ticks. */
    private const val MAX_SPAWNS_PER_TICK = 32

    // A null cap is a modest limit in some Krunch builds; the weld must hold under fast ship turns.
    private val WELD_MAX_FORCE_TORQUE = VSJointMaxForceTorque(Float.MAX_VALUE, Float.MAX_VALUE)

    // Keyed by VS dimension id. The server thread writes; the physics thread reads.
    private val byDim = ConcurrentHashMap<String, ConcurrentHashMap<Long, MundaneConcretionData>>()

    // Worldgen threads add; the server thread drains.
    private val spawnQueue = ConcurrentHashMap<ResourceKey<Level>, ConcurrentLinkedQueue<PendingConcretion>>()

    // Any thread fires chunk saves (C2ME serializes off the server thread). ChunkPos longs, by level.
    private val savedChunks = ConcurrentHashMap<ResourceKey<Level>, ConcurrentLinkedQueue<Long>>()

    // Server thread only. Chunks saved before the last level save; pruned at the next one, so their write is on disk.
    private val pruneDue = HashMap<ResourceKey<Level>, LongOpenHashSet>()

    // Server thread only.
    private val hosts = HostProbe()
    private val nearCaches = HashMap<String, OrbNear.Cache>()
    private val turn = Matrix3d()
    private val lastPushTick = HashMap<UUID, Long>()

    private val restored = RestoredBodies(MundaneConcretionHold::class.java)

    fun init() {
        restored.init()
        LifecycleEvent.SERVER_LEVEL_LOAD.register { level -> restore(level) }
        // Fabric fires SERVER_LEVEL_SAVE after the SavedData write; SERVER_STOPPING runs before the final save.
        LifecycleEvent.SERVER_LEVEL_SAVE.register { level ->
            parkSpawns(level)
            pruneUsedCells(level)
        }
        ChunkEvent.SAVE_DATA.register(ChunkEvent.SaveData { chunk, level, _ ->
            // From FEATURES on, the saved chunk holds its concretion feature and never generates it again.
            if (chunk.status.isOrAfter(ChunkStatus.FEATURES)) {
                savedChunks.computeIfAbsent(level.dimension()) { ConcurrentLinkedQueue() }.add(chunk.pos.toLong())
            }
        })
        LifecycleEvent.SERVER_STOPPING.register { server -> server.allLevels.forEach { parkSpawns(it) } }
        onServerLevelPostTick { level -> tick(level) }
        PlayerEvent.PLAYER_JOIN.register { player -> sendFullList(player) }
        PlayerEvent.CHANGE_DIMENSION.register { player, _, _ -> sendFullList(player) }
        // A respawn into a different dimension is not a CHANGE_DIMENSION event.
        PlayerEvent.PLAYER_RESPAWN.register { player, _ -> sendFullList(player) }
        PlayerEvent.PLAYER_QUIT.register { player -> lastPushTick.remove(player.uuid) }
        NetworkManager.registerReceiver(NetworkManager.Side.C2S, MundaneConcretionNetwork.PUSH) { buf, ctx ->
            val bodyId = buf.readLong()
            val blocked = Vector3d(buf.readFloat().toDouble(), buf.readFloat().toDouble(), buf.readFloat().toDouble())
            val moved = Vector3d(buf.readFloat().toDouble(), buf.readFloat().toDouble(), buf.readFloat().toDouble())
            val player = ctx.player as? ServerPlayer ?: return@registerReceiver
            ctx.queue { pushFromPlayer(player, bodyId, blocked, moved) }
        }
        MundaneConcretionMining.init()
        registerMundaneConcretionAssembly()
        MundaneConcretionBodyForce.register()
    }

    /** In singleplayer the JVM lives across worlds, and VS2 ids start again in each save. */
    fun clearSession() {
        byDim.clear()
        anyHeld = false
        spawnQueue.clear()
        savedChunks.clear()
        pruneDue.clear()
        nearCaches.clear()
        restored.clear()
        lastPushTick.clear()
        hosts.level = null
        MundaneConcretionMining.clearSession()
    }

    /** Any thread. */
    fun inVsDim(dimId: String): Map<Long, MundaneConcretionData>? = byDim[dimId]

    fun get(level: ServerLevel, bodyId: Long): MundaneConcretionData? = byDim[level.dimensionId]?.get(bodyId)

    /** True when no dimension has a concretion. For the per-move fast exit; any thread. */
    fun hasNone(): Boolean = !anyHeld

    // Entity.move reads this on each move; a walk of byDim there made an iterator each time.
    @Volatile private var anyHeld = false

    /** Server thread, after each change to [byDim]. */
    private fun refreshAnyHeld() {
        anyHeld = byDim.values.any { it.isNotEmpty() }
    }

    /** Ids of the concretions of [level] near a player. Server thread only; the array is shared. */
    fun near(level: ServerLevel): LongArray {
        val map = byDim[level.dimensionId] ?: return NO_IDS
        return nearCaches.getOrPut(level.dimensionId) { OrbNear.Cache() }.get(level, map.keys)
    }

    private val NO_IDS = LongArray(0)

    /** Worldgen entry point; any thread. */
    fun queueSpawn(dimension: ResourceKey<Level>, spawn: PendingConcretion) {
        spawnQueue.computeIfAbsent(dimension) { ConcurrentLinkedQueue() }.add(spawn)
    }

    /**
     * A concretion lodged in the stone of ship [shipId] at [inShip]; the next weld snaps it there. [unitKey] is the
     * unit of a fragment ship; null gives the concretion its own unit. Server thread.
     */
    @Suppress("LongParameterList") // Both poses of the new body, plus its host rules.
    fun spawnInShip(
        level: ServerLevel, shipId: Long, inShip: Vector3dc, inShipRot: Quaterniondc, worldPos: Vector3dc, worldRot: Quaterniondc,
        anyHost: Boolean = false, unitKey: String? = null,
    ): Long? {
        val hold = MundaneConcretionHold()
        hold.anyHost = anyHost
        if (unitKey != null) hold.unitKey = unitKey
        hold.hostShipId = shipId
        hold.inHost.set(inShip)
        hold.inHostRot.set(inShipRot)
        val bodyId = createBody(level, hold, worldPos, worldRot) ?: return null
        add(level, MundaneConcretionData(bodyId, level.dimensionId, hold))
        return bodyId
    }

    private fun restore(level: ServerLevel) {
        byDim.computeIfAbsent(level.dimensionId) { ConcurrentHashMap() }.clear()
        refreshAnyHeld()
    }

    /** VS2 saves each concretion's [MundaneConcretionHold] with its body, so its own body list is the index. */
    private fun indexBodies(level: ServerLevel) {
        val bodies = restored.take(level)
        if (bodies.isEmpty()) return
        val map = byDim.computeIfAbsent(level.dimensionId) { ConcurrentHashMap() }
        for (body in bodies) {
            val hold = body.getAttachment(MundaneConcretionHold::class.java) ?: continue
            if (hold.free && body.isStatic) {
                staticDebug("Mundane.indexBodies free", body.id, false, level, body.dimension) // STATIC-DEBUG: strip
                body.isStatic = false
            }
            val data = MundaneConcretionData(body.id, level.dimensionId, hold)
            map[body.id] = data
            joinUnit(level, data)
        }
        refreshAnyHeld()
        LOG.info("Mundane concretions in {} after load: {}", level.dimensionId, map.size)
        for (player in level.players()) sendFullList(player)
    }

    private fun sendFullList(player: ServerPlayer) {
        val ids = byDim[player.serverLevel().dimensionId]?.keys ?: emptySet()
        MundaneConcretionNetwork.sendFullList(player, ids)
    }

    /** Spawns still queued at a save go to disk, so a stop before the next tick loses none. */
    private fun parkSpawns(level: ServerLevel) {
        val queue = spawnQueue[level.dimension()] ?: return
        if (queue.isEmpty()) return
        val saved = MundaneConcretionSavedData.get(level)
        // A size snapshot: worldgen threads keep adding while this drains; the rest park on the next tick.
        repeat(queue.size) {
            val spawn = queue.poll() ?: return
            if (saved.useCell(spawn.originCell)) saved.pending.add(spawn)
            saved.setDirty()
        }
    }

    /** The double-spawn guard is for chunks that can generate again: a crash before their save. Saved chunks leave it. */
    private fun pruneUsedCells(level: ServerLevel) {
        val key = level.dimension()
        val saved = MundaneConcretionSavedData.getIfPresent(level)
        pruneDue.remove(key)?.let { saved?.pruneSaved(it) }
        val queue = savedChunks[key] ?: return
        val next = LongOpenHashSet()
        // A size snapshot: chunk saves keep coming while this drains.
        repeat(queue.size) { queue.poll()?.let { next.add(it) } }
        if (saved != null && !next.isEmpty()) pruneDue[key] = next
    }

    private fun tick(level: ServerLevel) {
        parkSpawns(level)
        indexBodies(level)
        MundaneConcretionSavedData.getIfPresent(level)?.let { if (it.pending.isNotEmpty()) spawnPending(level, it) }
        val map = byDim[level.dimensionId] ?: return
        hosts.level = level
        val bodies = level.shipObjectWorld.loadedBodies
        val killY = level.bodyKillY()
        var fallen = 0
        for (data in map.values) {
            val body = bodies.getById(data.bodyId)
            if (body == null) {
                forget(level, data)
                continue
            }
            if (isBelowKillPlane(body.kinematics.position.y(), killY)) {
                remove(level, data)
                fallen++
                continue
            }
            // While the unit is WAKING, BodyUnits alone sets the static flag.
            val state = level.bodyUnits.stateOf(data.unitKey)
            val active = state == null || state == UnitState.ACTIVE
            if (!data.free) {
                tickHost(level, data, body, active)
            } else if (active && body.isStatic) {
                staticDebug("Mundane.tick free", body.id, false, level, body.dimension) // STATIC-DEBUG: strip
                body.isStatic = false
            }
        }
        if (fallen > 0) LOG.info("Mundane concretions in {}: {} fell under the Ygann kill plane", level.dimensionId, fallen)
    }

    private fun spawnPending(level: ServerLevel, saved: MundaneConcretionSavedData) {
        var made = 0
        val it = saved.pending.iterator()
        while (it.hasNext() && made < MAX_SPAWNS_PER_TICK) {
            val spawn = it.next()
            val hold = MundaneConcretionHold()
            hold.inHost.set(spawn.x, spawn.y, spawn.z)
            hold.inHostRot.set(spawn.rotation)
            val bodyId = createBody(level, hold) ?: break
            add(level, MundaneConcretionData(bodyId, level.dimensionId, hold))
            it.remove()
            made++
        }
        if (made > 0) saved.setDirty()
    }

    /** [join] is false for a unit wake, which joins the body itself. */
    private fun add(level: ServerLevel, data: MundaneConcretionData, join: Boolean = true) {
        byDim.computeIfAbsent(level.dimensionId) { ConcurrentHashMap() }[data.bodyId] = data
        anyHeld = true
        if (join) joinUnit(level, data)
        MundaneConcretionNetwork.broadcastAdded(level, data.bodyId)
    }

    private fun joinUnit(level: ServerLevel, data: MundaneConcretionData) {
        level.bodyUnits.join(data.unitKey, data.bodyId, MundaneConcretionCodec, if (data.hostShipId == NO_SHIP) 0L else data.hostShipId)
    }

    /** A fragment ship's unit, else the concretion's own. */
    private fun unitKeyFor(level: ServerLevel, data: MundaneConcretionData): String {
        val ship = if (data.free || data.hostShipId == NO_SHIP) null else level.bodyUnits.unitOfShip(data.hostShipId)
        return ship ?: data.hold.selfKey
    }

    /** After a host change. */
    private fun rekey(level: ServerLevel, data: MundaneConcretionData) {
        val key = unitKeyFor(level, data)
        if (key == data.unitKey) return
        data.unitKey = key
        joinUnit(level, data)
    }

    /**
     * A unit wake: a static body with the stored hold, at the stored WORLD pose, or at its host cell in a loaded host
     * ship, which can move while the unit sleeps. The weld comes from the host tick.
     */
    internal fun restoreStored(level: ServerLevel, position: Vector3dc, rotation: Quaterniondc, hold: MundaneConcretionHold): Long? {
        val ship = if (hold.hostShipId == NO_SHIP) null else level.shipObjectWorld.loadedShips.getById(hold.hostShipId)
        val bodyId = if (ship == null) {
            createBody(level, hold, position, rotation)
        } else {
            createBody(
                level, hold, ship.transform.shipToWorld.transformPosition(hold.inHost, Vector3d()),
                Quaterniond(ship.transform.shipToWorldRotation).mul(hold.inHostRot),
            )
        } ?: return null
        add(level, MundaneConcretionData(bodyId, level.dimensionId, hold), join = false)
        return bodyId
    }

    /** A unit store: the body goes in the same tick, so only the index and the weld go here. */
    internal fun forget(level: ServerLevel, bodyId: Long) {
        get(level, bodyId)?.let { forget(level, it) }
    }

    /** The body goes in this tick, and VS2 drops its weld with it; a second removeJoint logs an error. */
    internal fun forgetDeleted(level: ServerLevel, bodyId: Long) {
        val data = get(level, bodyId) ?: return
        data.jointPending = false
        data.jointId = null
        data.carriedJointId = null
        forget(level, data)
    }

    internal fun isWelded(level: ServerLevel, bodyId: Long): Boolean {
        val data = get(level, bodyId) ?: return false
        return data.free || data.hostShipId == NO_SHIP || data.jointId != null
    }

    /** Drops a concretion whose body is gone by other means, as a VS2 command. */
    private fun forget(level: ServerLevel, data: MundaneConcretionData) {
        level.bodyUnits.leave(data.bodyId)
        releaseJoint(level, data)
        byDim[level.dimensionId]?.remove(data.bodyId)
        refreshAnyHeld()
        MundaneConcretionNetwork.broadcastRemoved(level, data.bodyId)
    }

    /** Takes the concretion out of the game, body and all. */
    fun remove(level: ServerLevel, data: MundaneConcretionData) {
        forget(level, data)
        level.deleteBodyWhenLanded(data.bodyId)
    }

    private fun createBody(
        level: ServerLevel, hold: MundaneConcretionHold, position: Vector3dc = hold.inHost, rotation: Quaterniondc = hold.inHostRot,
    ): Long? {
        val shipWorld = level.shipObjectWorld
        val id = try {
            shipWorld.createBody(
                VsBodyCreateData(
                    dimensionId = level.dimensionId,
                    inertiaData = vsCore.newShipInertiaData(Vector3d(), CONCRETION_MASS, Matrix3d(CONCRETION.inertia)),
                    kinematics = vsCore.newBodyKinematics(
                        Vector3d(), Vector3d(), Vector3d(position), Quaterniond(rotation), Vector3d(1.0), Vector3d(),
                    ),
                    collisionShape = concretionBodyShape,
                    isStatic = true,
                    collisionMask = -1,
                    staticFrictionCoefficient = 0.3,
                    dynamicFrictionCoefficient = 0.3,
                    restitutionCoefficient = 0.1,
                ),
            ).id
        } catch (t: Throwable) {
            LOG.warn("Mundane concretion body creation failed at {}", hold.inHost, t)
            return null
        }
        level.markBodyCreated(id)
        val body = shipWorld.loadedBodies.getById(id)
        if (body == null) {
            LOG.warn("Mundane concretion body {} is not loaded after creation", id)
            level.deleteBodyWhenLanded(id)
            return null
        }
        staticDebug("Mundane.createBody", id, true, level, body.dimension) // STATIC-DEBUG: strip
        body.setAttachment(hold)
        return id
    }

    /** A WAKING unit gets only its weld, so the wake can end; host loss waits for ACTIVE. */
    private fun tickHost(level: ServerLevel, data: MundaneConcretionData, body: ServerBaseVsBody, active: Boolean) {
        hosts.anyHost = data.anyHost
        val ship = if (data.hostShipId == NO_SHIP) null else level.shipObjectWorld.loadedShips.getById(data.hostShipId)
        if (data.hostShipId != NO_SHIP && ship == null) {
            onHostShipMissing(level, data, body, active)
            return
        }
        val p = data.inHost
        if (ship == null && !level.hasChunk(Mth.floor(p.x) shr 4, Mth.floor(p.z) shr 4)) return
        if (ship != null && active) ConcretionLift.hold(level, ship.id)
        if (touchesHost(p.x, p.y, p.z, turn.set(data.inHostRot), hosts)) {
            if (ship == null) {
                if (active && !body.isStatic) {
                    staticDebug("Mundane.tickHost unhosted", body.id, true, level, body.dimension) // STATIC-DEBUG: strip
                    body.isStatic = true
                }
            } else {
                ensureJoint(level, data, body, ship, active)
                if (active && data.jointId != null && body.isStatic) {
                    staticDebug("Mundane.tickHost jointed host=${data.hostShipId} joint=${data.jointId}", body.id, false, level, body.dimension) // STATIC-DEBUG: strip
                    body.isStatic = false
                }
            }
            return
        }
        // VS2 removes the old blocks of a move before it places the new ones.
        if (!active || ShipMoves.isMovingBlocks(level)) return
        releaseJoint(level, data)
        if (ship == null) {
            rehostOrFree(level, data, body, Vector3d(body.kinematics.position), Quaterniond(body.kinematics.rotation), data.hostShipId)
            return
        }
        // A lump not yet welded still sits at its spawn or wake pose; the host cell's pose now is the true one.
        val worldPos = ship.transform.shipToWorld.transformPosition(data.inHost, Vector3d())
        val worldRot = Quaterniond(ship.transform.shipToWorldRotation).mul(data.inHostRot)
        body.setTransform(worldPos, worldRot, Vector3d(ship.transform.shipToWorldScaling))
        rehostOrFree(level, data, body, worldPos, worldRot, data.hostShipId)
    }

    private fun onHostShipMissing(level: ServerLevel, data: MundaneConcretionData, body: ServerBaseVsBody, active: Boolean) {
        // The weld cannot be trusted across a ship unload; the next load welds again.
        releaseJoint(level, data)
        if (!active || level.shipObjectWorld.allShips.getById(data.hostShipId) != null) return
        rehostOrFree(level, data, body, Vector3d(body.kinematics.position), Quaterniond(body.kinematics.rotation), data.hostShipId)
    }

    /** Catches a host move that sent no event, as a Krunch fracture of 8 blocks or fewer does. */
    private fun rehostOrFree(
        level: ServerLevel, data: MundaneConcretionData, body: ServerBaseVsBody, centre: Vector3dc, rotation: Quaterniondc, formerShip: Long,
    ) {
        hosts.anyHost = data.anyHost
        if (formerShip != NO_SHIP && touchesHost(centre.x(), centre.y(), centre.z(), turn.set(rotation), hosts)) {
            host(level, data, body, null, centre, rotation)
            return
        }
        val reach = CONCRETION.boundingRadius + CONCRETION_TOUCH_MARGIN
        val box = AABBd(centre.x() - reach, centre.y() - reach, centre.z() - reach, centre.x() + reach, centre.y() + reach, centre.z() + reach)
        for (other in level.getShipsIntersecting(box)) {
            if (other.id == formerShip) continue
            val local = other.transform.worldToShip.transformPosition(centre, Vector3d())
            val localRotation = Quaterniond(other.transform.shipToWorldRotation).conjugate().mul(rotation)
            if (!touchesHost(local.x, local.y, local.z, turn.set(localRotation), hosts)) continue
            host(level, data, body, other, local, localRotation)
            return
        }
        data.free = true
        data.hostShipId = NO_SHIP
        staticDebug("Mundane.onHostShipMissing", body.id, false, level, body.dimension) // STATIC-DEBUG: strip
        body.isStatic = false
        rekey(level, data)
    }

    @Suppress("LongParameterList") // The new host and the pose in its frame.
    private fun host(
        level: ServerLevel, data: MundaneConcretionData, body: ServerBaseVsBody, ship: Ship?, inHost: Vector3dc, inHostRot: Quaterniondc,
    ) {
        data.hostShipId = ship?.id ?: NO_SHIP
        data.inHost.set(inHost)
        data.inHostRot.set(inHostRot)
        data.clearPush()
        staticDebug("Mundane.host newHost=${ship?.id}", body.id, ship == null, level, body.dimension) // STATIC-DEBUG: strip
        body.isStatic = ship == null
        rekey(level, data)
    }

    /** Called by the move events: the concretion now sits at [inHost] in [shipId]'s shipyard. */
    fun moveToShip(level: ServerLevel, data: MundaneConcretionData, shipId: Long, inHost: Vector3dc, inHostRot: Quaterniondc) {
        releaseJoint(level, data)
        data.hostShipId = shipId
        data.inHost.set(inHost)
        data.inHostRot.set(inHostRot)
        rekey(level, data)
    }

    /** Snaps the body to its place in the ship, then welds it there, as the cage does on its pedestal. */
    private fun ensureJoint(level: ServerLevel, data: MundaneConcretionData, body: ServerBaseVsBody, ship: Ship, active: Boolean) {
        val carried = data.carriedJointId
        if (carried != null) {
            awaitCarried(level, data, body, ship, carried)
            return
        }
        if (data.jointId != null || data.jointPending) return
        // A joint to a body that physics has not seen yet fails in VS2, and a delete in between strands it.
        if (!level.isBodyLanded(data.bodyId)) return
        // A waking body stays static; the release makes it dynamic with the weld already in place.
        if (active) {
            staticDebug("Mundane.ensureJoint", body.id, false, level, body.dimension) // STATIC-DEBUG: strip
            body.isStatic = false
        }
        snapToHost(data, body, ship)
        val joint = VSFixedJoint(
            shipId0 = data.bodyId,
            pose0 = VSJointPose(Vector3d(), Quaterniond()),
            shipId1 = ship.id,
            pose1 = VSJointPose(Vector3d(data.inHost), Quaterniond(data.inHostRot)),
            maxForceTorque = WELD_MAX_FORCE_TORQUE,
            compliance = 0.0,
        )
        val gtpa = ValkyrienSkiesMod.getOrCreateGTPA(level.dimensionId)
        val shipId = ship.id
        data.jointPending = true
        gtpa.addJoint(joint, 0) { id: Int ->
            level.executeOrSchedule {
                // A release clears the flag, so a late callback drops its joint and never blocks a new weld.
                val wanted = data.jointPending
                data.jointPending = false
                if (wanted && get(level, data.bodyId) === data && !data.free && data.hostShipId == shipId) {
                    data.jointId = id
                } else {
                    level.retireJoint(id)
                }
            }
        }
    }

    // As the Shulker Strut lid: the body takes the host's scale, so it fills the same shipyard cells.
    private fun snapToHost(data: MundaneConcretionData, body: ServerBaseVsBody, ship: Ship) = body.setTransform(
        ship.transform.shipToWorld.transformPosition(data.inHost, Vector3d()),
        Quaterniond(ship.transform.shipToWorldRotation).mul(data.inHostRot),
        Vector3d(ship.transform.shipToWorldScaling),
    )

    /**
     * VS restores a carried weld only when the ship's blocks are loaded, and nothing else holds the lump until then.
     * A static hold would stop the moving ship at the moment the weld is back.
     */
    private fun awaitCarried(level: ServerLevel, data: MundaneConcretionData, body: ServerBaseVsBody, ship: Ship, id: Int) {
        if (ValkyrienSkiesMod.getOrCreateGTPA(level.dimensionId).getJointById(id) != null) {
            data.carriedJointId = null
            data.jointId = id
        } else if (SavedJoints.reclaim(level, id, data.bodyId, ship.id) < 0) {
            data.carriedJointId = null
        } else {
            snapToHost(data, body, ship)
        }
    }

    private fun releaseJoint(level: ServerLevel, data: MundaneConcretionData) {
        data.jointPending = false
        val id = data.jointId ?: data.carriedJointId ?: return
        data.jointId = null
        data.carriedJointId = null
        level.retireJoint(id)
    }

    /** Server thread. Only a free lump moves; one in stone stays fixed. */
    fun pushFromEntity(
        level: ServerLevel, bodyId: Long, blocked: Vector3dc, entityVelocity: Vector3dc, entityCentre: Vector3dc, entityMass: Double,
    ) {
        val data = get(level, bodyId) ?: return
        if (!data.free) return
        val body = level.shipObjectWorld.loadedBodies.getById(bodyId) ?: return
        if (body.isStatic) return
        val kinematics = body.kinematics
        val impulse = entityPushImpulse(blocked, entityVelocity, kinematics.velocity, entityMass, body.inertiaData.mass, Vector3d())
        if (impulse.lengthSquared() == 0.0) return
        val offset = Vector3d(entityCentre).sub(kinematics.position)
        val reach = CONCRETION.boundingRadius * kinematics.scaling.x()
        if (offset.lengthSquared() > reach * reach) offset.normalize(reach)
        data.offerPush(ConcretionPush(impulse, offset))
    }

    // The client stops its own player at the boxes, so the server never sees that player's move blocked.
    private fun pushFromPlayer(player: ServerPlayer, bodyId: Long, blocked: Vector3d, moved: Vector3d) {
        val level = player.serverLevel()
        if (player.isSpectator || !player.isAlive || !blocked.isFinite || !moved.isFinite) return
        if (lastPushTick.put(player.uuid, level.gameTime) == level.gameTime) return
        val body = level.shipObjectWorld.loadedBodies.getById(bodyId) ?: return
        val box = player.boundingBox
        val centre = Vector3d(box.center.x, box.center.y, box.center.z)
        val reach = CONCRETION.boundingRadius * body.kinematics.scaling.x() + box.size + MAX_PUSH_GAP
        if (centre.distanceSquared(body.kinematics.position) > reach * reach) return
        if (moved.lengthSquared() > MAX_PLAYER_MOVE * MAX_PLAYER_MOVE) moved.normalize(MAX_PLAYER_MOVE)
        pushFromEntity(level, bodyId, blocked, moved.mul(TICKS_PER_SECOND.toDouble()), centre, player.hitboxMass())
    }

    /** Blocks per tick: about a sprint jump. Bounds a client claim. */
    private const val MAX_PLAYER_MOVE = 0.6

    /** Blocks of slack for ping between the player and the lump. */
    private const val MAX_PUSH_GAP = 1.0

    /** Host cells in the level, shipyard cells included. An unloaded cell counts as a host: never free on missing data. */
    private class HostProbe : CellProbe {
        var level: ServerLevel? = null

        /** Any solid block counts, not only [HOSTS]. */
        var anyHost = false
        private val cursor = BlockPos.MutableBlockPos()

        override fun test(x: Int, y: Int, z: Int): Boolean {
            val level = checkNotNull(level)
            if (!level.hasChunk(x shr 4, z shr 4)) return true
            val state = level.getBlockState(cursor.set(x, y, z))
            if (!anyHost) return state.`is`(HOSTS)
            return isSolidHost(state.isAir, !state.fluidState.isEmpty, !state.getCollisionShape(level, cursor).isEmpty)
        }
    }

    /**
     * Moves the records of jumping concretions to the new dimension, with the weld that VS carries. A lump whose host jumps without it is set free where it stays.
     */
    object JumpCarry : DimensionJumpListener {
        override fun beforeJump(jump: DimensionJump) {
            val map = byDim[jump.source.dimensionId] ?: return
            if (map.isEmpty()) return
            for (data in map.values.toList()) {
                val hosted = !data.free && data.hostShipId != NO_SHIP
                when (concretionJumpFate(jump.moves(data.bodyId), hosted, hosted && jump.moves(data.hostShipId))) {
                    ConcretionJumpFate.STAYS -> Unit
                    ConcretionJumpFate.LEFT_BEHIND -> leftBehind(jump.source, data)
                    ConcretionJumpFate.CARRIED -> carry(jump, map, data, free = false)
                    ConcretionJumpFate.CARRIED_FREE -> carry(jump, map, data, free = true)
                }
            }
            refreshAnyHeld()
        }
    }

    private fun carry(jump: DimensionJump, map: MutableMap<Long, MundaneConcretionData>, data: MundaneConcretionData, free: Boolean) {
        // A pending weld drops itself in its callback. VS drops the weld to a host that stays.
        val joint = if (free) null else data.jointId ?: data.carriedJointId
        data.jointPending = false
        data.jointId = null
        data.carriedJointId = null
        map.remove(data.bodyId)
        MundaneConcretionNetwork.broadcastRemoved(jump.source, data.bodyId)
        if (free) {
            data.free = true
            data.hostShipId = NO_SHIP
        }
        val bodyId = data.bodyId
        val hold = data.hold
        val hostShipId = data.hostShipId
        val inHost = Vector3d(data.inHost)
        jump.onArrival { dest ->
            // From the saved copy, as the arrival can run more than once.
            hold.inHost.set(jump.shifts.mapPoint(hostShipId, inHost))
            arriveFromJump(dest, bodyId, hold, joint)
        }
    }

    /** False until the body is loaded in [dest]; the host tick there takes [joint] back, or welds again. */
    private fun arriveFromJump(dest: ServerLevel, bodyId: Long, hold: MundaneConcretionHold, joint: Int?): Boolean {
        val world = dest.shipObjectWorld
        if (world.allBodies.getById(bodyId)?.dimension != dest.dimensionId) {
            LOG.warn("Mundane concretion {} left {} before its jump settled", bodyId, dest.dimensionId)
            return true
        }
        if (world.loadedBodies.getById(bodyId) == null) return false
        val data = MundaneConcretionData(bodyId, dest.dimensionId, hold)
        data.carriedJointId = joint
        data.unitKey = unitKeyFor(dest, data)
        add(dest, data)
        return true
    }

    private fun leftBehind(level: ServerLevel, data: MundaneConcretionData) {
        releaseJoint(level, data)
        data.free = true
        data.hostShipId = NO_SHIP
        rekey(level, data)
    }

    /** A probe for other callers on the server thread. */
    fun hostProbe(level: ServerLevel, anyHost: Boolean): CellProbe {
        hosts.level = level
        hosts.anyHost = anyHost
        return hosts
    }
}
