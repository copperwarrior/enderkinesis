package org.shipwrights.enderkinesis.blockentity

import org.shipwrights.enderkinesis.util.staticDebug // STATIC-DEBUG: strip
import it.unimi.dsi.fastutil.ints.IntOpenHashSet
import it.unimi.dsi.fastutil.longs.Long2DoubleOpenHashMap
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import kotlin.random.Random
import net.minecraft.core.BlockPos
import net.minecraft.nbt.CompoundTag
import net.minecraft.network.protocol.Packet
import net.minecraft.network.protocol.game.ClientGamePacketListener
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket
import net.minecraft.server.level.ServerLevel
import net.minecraft.sounds.SoundSource
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.effect.MobEffectInstance
import net.minecraft.world.entity.player.Player
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.block.state.properties.BlockStateProperties
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec3
import org.joml.Vector3d
import org.shipwrights.enderkinesis.block.CrepusculiteLatticeBlock
import org.shipwrights.enderkinesis.dimension.YgannAbyss
import org.joml.primitives.AABBd
import org.shipwrights.enderkinesis.body.bodyHoldsOwnGravity
import org.shipwrights.enderkinesis.physics.BodyBuoyancy
import org.shipwrights.enderkinesis.physics.CrepusculiteLatticeForceInducer
import org.shipwrights.enderkinesis.util.standaloneBodyIds
import org.valkyrienskies.mod.common.shipObjectWorld
import org.shipwrights.enderkinesis.physics.GerstnerOcean
import org.shipwrights.enderkinesis.physics.LatticeCatchZone
import org.shipwrights.enderkinesis.physics.LatticeHullVolume
import org.shipwrights.enderkinesis.physics.LatticeOcean
import org.shipwrights.enderkinesis.physics.LatticeRegistry
import org.shipwrights.enderkinesis.physics.OceanDepth
import org.shipwrights.enderkinesis.registry.EKBlockEntities
import org.shipwrights.enderkinesis.registry.EKEffects
import org.shipwrights.enderkinesis.registry.EKParticles
import org.shipwrights.enderkinesis.registry.EKSounds
import org.valkyrienskies.mod.api.isBlockInShipyard
import org.valkyrienskies.core.api.ships.Ship
import org.valkyrienskies.mod.common.getLoadedShipManagingPos
import org.valkyrienskies.mod.common.getShipManagingPos
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.core.api.VsBeta

@OptIn(GameTickOnly::class, VsBeta::class)
class CrepusculiteLatticeBlockEntity(pos: BlockPos, state: BlockState) :
    BlockEntity(EKBlockEntities.CREPUSCULITE_LATTICE.get(), pos, state) {

    /** Rescan the ship's blocks at most this often (server ticks); a full scan is expensive. */
    private var rescanCooldown = 0
    private var publishedZone: LatticeCatchZone? = null
    private var lastScanMass = Double.NaN
    private var lastScanBox = 0L
    private var forcedRescanIn = 0
    private var lastSplashSoundTick = 0L

    /** Ids of the entities in the ocean, for the catch sound. Server thread only. */
    private val caught = IntOpenHashSet()
    private val caughtPrev = IntOpenHashSet()

    /** Ship-local block triples (x,y,z flattened). VS2 ships routinely roll/invert, so the
     *  ship's Y axis must never be collapsed — world up is the only valid vertical. */
    private var shipBlocks: IntArray = IntArray(0)

    /** Subset of [shipBlocks] with at least one empty neighbour — only these can touch water. */
    private var exteriorBlocks: IntArray = IntArray(0)

    /** Previous-tick depth below the wavy surface, keyed by ship-local position so the splash
     *  trigger survives ship translation/rotation. */
    private val blockPrevDepth = Long2DoubleOpenHashMap()

    /** Lowest / highest solid Y per ship-local (x,z) column. Enclosure (dry interior room, not
     *  floatable) requires a solid block both above AND below the entity in its own column —
     *  intrinsic to block layout, valid at any ship orientation. */
    private val colMinY = Long2IntOpenHashMap().apply { defaultReturnValue(Int.MAX_VALUE) }
    private val colMaxY = Long2IntOpenHashMap().apply { defaultReturnValue(Int.MIN_VALUE) }

    /**
     * The virtual ocean's sea level — the lattice's world Y. Captured continuously while the
     * lattice is a *free world block* (the only time its true world position is unambiguous) and
     * persisted in NBT. VS2's [ShipAssembler] copies block-entity NBT through assembly
     * (`saveWithFullMetadata()` → `load`), so the freshly-built ship's lattice already knows the
     * correct sea level on its very first tick — instead of reading a not-yet-settled ship
     * transform and freezing a y≈0 value.
     */
    private var seaLevel: Double? = null

    /**
     * The dimension [seaLevel] was captured in (id string), persisted alongside it. A cross-
     * dimension ship teleport recreates this BE in the new dimension from NBT, so a runtime
     * "last dimension" field would always start null and never detect the change — only the
     * *persisted* capture dimension reveals that the stored [seaLevel] is now stale.
     */
    private var seaLevelDim: String? = null

    /**
     * How far the sea stands above the lattice while the ship floats ([seaLevel] − the lattice's world Y), smoothed
     * over [DRAFT_SMOOTH_TICKS] so a bobbing ship carries its rest value. Persisted: a cross-dimension teleport rebuilds
     * the sea at the new lattice Y plus this draft, so the ship lands at the depth it already floated at. Only the
     * relative draft carries over, so a Shell of Tides nudge stays transient.
     */
    private var draft: Double? = null

    /** Packed RGB tint applied to the wave mesh and ocean particles. Null means use
     *  the default ender-purple; non-null comes from a dyed lattice. */
    private var tintRgb: Int? = null

    /** The id that Shells of Tides keep, or [NO_SHELL_ID]. Block entity data goes with each move; the position does not. */
    var shellId: Long = NO_SHELL_ID
        private set

    private val intensityPos = Vector3d()
    private val zoneCentre = Vector3d()
    private val zoneAxis = Vector3d()
    private var marginHx = Double.NaN
    private var marginHz = Double.NaN
    private var cachedMargin = 0.0
    private var clientIntensity = 0.0
    private var clientIntensityX = 0
    private var clientIntensityZ = 0
    private var clientIntensityWaterLine = Double.NaN
    private var clientIntensityTick = 0L

    /**
     * Nudge this lattice's sea level by [delta] blocks (the Shell of Tides). The edit is
     * intentionally transient: deactivation or a cross-dimension teleport re-captures [seaLevel].
     * An inactive lattice has no sea level to move.
     */
    fun nudgeSeaLevel(delta: Double) {
        val previous = seaLevel ?: return
        seaLevel = previous + delta
        markChangedAndSync()
    }

    /** [shellId], made now if there is none. Server side. */
    fun getOrCreateShellId(): Long {
        if (shellId == NO_SHELL_ID) {
            shellId = Random.nextLong(1L, Long.MAX_VALUE)
            markChangedAndSync()
        }
        return shellId
    }

    /** Set the wave/particle tint to the given packed RGB. Persisted in NBT and synced to
     *  clients so the mesh renderer + ocean particles pick it up on the next tick. */
    fun setTint(rgb: Int) {
        tintRgb = rgb
        markChangedAndSync()
    }

    /** Persist + push the BE data packet to nearby clients. `setChanged()` alone only marks
     *  the chunk dirty for save — it does NOT trigger the [getUpdatePacket] network packet,
     *  so a state mutation (e.g. nudging the sea level) wouldn't reach the client until the
     *  chunk reloaded. `level.sendBlockUpdated(..., UPDATE_CLIENTS)` schedules the packet
     *  on the next world-update flush, which is what propagates `seaLevel` / `seaLevelDim`
     *  to the mesh renderer's view of the lattice's water plane. */
    private fun markChangedAndSync() {
        setChanged()
        val l = level
        if (l is ServerLevel) {
            l.sendBlockUpdated(blockPos, blockState, blockState, Block.UPDATE_CLIENTS)
        }
    }

    override fun setRemoved() {
        this.level?.let {
            LatticeRegistry.unregister(it, this)
            LatticeRegistry.untrackShellBound(it, this)
        }
        super.setRemoved()
    }

    /**
     * Common per-tick entry — runs on *both* sides. Computes this lattice's current
     * [LatticeCatchZone] (world ellipsoid + sea level + Gerstner params) and publishes it to
     * [LatticeRegistry] so the [CrepusculiteLatticeFluidProbe] can read it without doing any
     * ship transforms per entity. On the server side, then runs the existing [serverTick]
     * (force application, particles, effect bookkeeping). On the client side, only the
     * publish runs — that's enough to give the client mixin the same-tick "in water" answer.
     */
    fun commonTick(level: Level, pos: BlockPos, state: BlockState) {
        if (shellId != NO_SHELL_ID) LatticeRegistry.trackShellBound(level, this)
        publishZone(level, pos)
        if (level is ServerLevel) serverTick(level, pos, state)
    }

    /**
     * Compute the world-space catch zone for this lattice and publish it to the registry.
     *
     *  Failure modes that *unregister* (so the probe doesn't keep a stale zone):
     *   - the lattice is redstone-off (density 0).
     *   - ship resolves to null (BE in shipyard chunk but ship gone, or in world with no
     *     managing ship — the latter happens briefly during cross-dim teleport).
     *   - shipAABB is null (ship has no contributing blocks yet).
     *   - sea level not yet captured (BE hasn't been free-world ticked or had it stamped).
     *   - inflated ellipsoid extents collapse to non-positive (degenerate ship).
     */
    private fun publishZone(level: Level, pos: BlockPos) {
        if (!isActive(this)) return withdrawZone(level)
        val ship = level.getLoadedShipManagingPos(pos)
        if (ship == null) return withdrawZone(level)
        val sb = ship.shipAABB
        if (sb == null) return withdrawZone(level)
        val waterLineY = waterLine(level, pos, ship) ?: return withdrawZone(level)

        // SHIP-LOCAL AABB drives the ellipse: extents come from the hull's own box, so
        // the ocean's size/shape is constant — a world AABB balloons up to √2 on yawed
        // ships and breathes as they turn. Centre is the local centre in world space.
        val s2w = ship.transform.shipToWorld
        val centre = zoneCentre.set(
            (sb.minX() + sb.maxX()) * 0.5,
            (sb.minY() + sb.maxY()) * 0.5,
            (sb.minZ() + sb.maxZ()) * 0.5,
        )
        s2w.transformPosition(centre)
        val cx = centre.x; val cy = centre.y; val cz = centre.z
        val hx = (sb.maxX() - sb.minX()) * 0.5
        val hz = (sb.maxZ() - sb.minZ()) * 0.5
        val margin = marginFor(hx, hz)
        val ax = hx + margin
        val ay = (sb.maxY() - sb.minY()) * 0.5 * AABB_INFLATE + AABB_MARGIN
        val az = hz + margin
        if (ax <= 0.0 || ay <= 0.0 || az <= 0.0) return withdrawZone(level)
        // Ellipse orientation = ship yaw (local X axis in world, horizontal part).
        val xAxis = zoneAxis.set(1.0, 0.0, 0.0)
        s2w.transformDirection(xAxis)
        val yaw = Math.atan2(-xAxis.z, xAxis.x)
        val yawCos = Math.cos(yaw)
        val yawSin = Math.sin(yaw)

        // The inducer is a server-only VS2 attachment. The client calculates the same
        // intensity from the depth formula, which is the same on the two sides.
        val waveTime: Double
        val waveIntensity: Double
        if (level is ServerLevel) {
            // Re-look up the ship through the ServerLevel-typed extension so the receiver
            // has the [LoadedServerShip] type with getAttachment. The base-Level overload
            // we used above returns the wider [Ship] interface which doesn't expose it.
            val serverShip = level.getLoadedShipManagingPos(pos)
            val inducer = serverShip?.getAttachment(CrepusculiteLatticeForceInducer::class.java)
            waveTime = inducer?.waveTime ?: level.gameTime.toDouble()
            waveIntensity = inducer?.waveIntensity ?: 1.0
        } else {
            waveTime = level.gameTime.toDouble()
            waveIntensity = clientWaveIntensityAt(level, pos, s2w, waterLineY)
        }

        val off = CrepusculiteLatticeBlock.OFF_POWER
        val strength = (off - blockState.getValue(BlockStateProperties.POWER)).coerceAtLeast(0).toFloat() / off

        // Tint defaults to the static ender-purple; a dyed lattice overrides it AND
        // flips `dyed=true` so the zone's derived deep/foam shades come into play.
        val rgb = tintRgb
        val zone = if (rgb != null) {
            val tr = ((rgb shr 16) and 0xFF) / 255f
            val tg = ((rgb shr 8) and 0xFF) / 255f
            val tb = (rgb and 0xFF) / 255f
            LatticeCatchZone(
                cx, cy, cz, ax, ay, az, waterLineY, waveTime, waveIntensity,
                yawCos, yawSin, tr, tg, tb, dyed = true, shipId = ship.id, strength = strength,
            )
        } else {
            LatticeCatchZone(
                cx, cy, cz, ax, ay, az, waterLineY, waveTime, waveIntensity, yawCos, yawSin,
                shipId = ship.id, strength = strength,
            )
        }
        // Owner rule: one ocean for each ship, from its highest lattice. The mesh, the
        // particles, the fluid probe and the float effect all read the registry.
        for ((other, otherZone) in LatticeRegistry.entries(level)) {
            if (other === this || otherZone.shipId != ship.id || other.isRemoved) continue
            if (comparePos(other.blockPos, blockPos) > 0) return withdrawZone(level)
        }
        publishedZone = zone
        LatticeRegistry.publish(level, this, zone)
    }

    private fun withdrawZone(level: Level) {
        publishedZone = null
        LatticeRegistry.unregister(level, this)
    }

    /** Depth-driven wave intensity: wave plane height vs the terrain beneath the lattice's
     *  current world column. Client and server must get the same value. */
    private fun waveIntensityAt(
        level: Level, pos: BlockPos, shipToWorld: org.joml.Matrix4dc, waterLineY: Double,
    ): Double {
        // Ygann's Abyss is totally void — the heightmap reads as min-build-height everywhere,
        // so the normal depth-from-terrain calc would saturate to max intensity.
        if (level.dimension() == YgannAbyss.LEVEL_KEY) return YGANN_ABYSS_WAVE_INTENSITY
        val lw = intensityPos.set(pos.x + 0.5, pos.y + 0.5, pos.z + 0.5)
        shipToWorld.transformPosition(lw)
        // Shared depth metric: heightmap in open dims, downward floor scan under a ceiling
        // (Nether's roof heightmap would give one flat intensity dimension-wide).
        val terrainY = OceanDepth.terrainY(level, Math.floor(lw.x).toInt(), Math.floor(lw.z).toInt(), waterLineY)
        return GerstnerOcean.intensityFor(waterLineY, terrainY)
    }

    // A pure function of the hull extents, so the cache keeps server and client equal.
    private fun marginFor(hx: Double, hz: Double): Double {
        if (hx != marginHx || hz != marginHz) {
            cachedMargin = footprintMargin(hx, hz)
            marginHx = hx
            marginHz = hz
        }
        return cachedMargin
    }

    // The terrain scan runs again on a new column or sea level, and on a slow cadence for terrain edits.
    private fun clientWaveIntensityAt(
        level: Level, pos: BlockPos, shipToWorld: org.joml.Matrix4dc, waterLineY: Double,
    ): Double {
        if (level.dimension() == YgannAbyss.LEVEL_KEY) return YGANN_ABYSS_WAVE_INTENSITY
        val lw = intensityPos.set(pos.x + 0.5, pos.y + 0.5, pos.z + 0.5)
        shipToWorld.transformPosition(lw)
        val bx = Math.floor(lw.x).toInt()
        val bz = Math.floor(lw.z).toInt()
        val age = level.gameTime - clientIntensityTick
        if (bx != clientIntensityX || bz != clientIntensityZ || waterLineY != clientIntensityWaterLine ||
            age !in 0 until CLIENT_INTENSITY_REFRESH_TICKS
        ) {
            clientIntensity = GerstnerOcean.intensityFor(waterLineY, OceanDepth.terrainY(level, bx, bz, waterLineY))
            clientIntensityX = bx
            clientIntensityZ = bz
            clientIntensityWaterLine = waterLineY
            clientIntensityTick = level.gameTime
        }
        return clientIntensity
    }

    /**
     * Stamp the sea level directly (the lattice's world Y), used by the geode worldgen feature: a
     * generated lattice is assembled into a ship before its block entity ever ticks as a free
     * world block, so [serverTick] never gets to record it. Set here at creation it persists
     * through VS2 assembly via [saveAdditional]/[load] like the player-built case. Only sets if
     * not already known, so it never clobbers a real captured value.
     */
    fun captureSeaLevel(worldY: Double) {
        if (seaLevel == null) {
            seaLevel = worldY
            markChangedAndSync()
        }
    }

    /** FORCE the sea level (worldgen assembly): structure templates can carry a stale
     *  captured level from the world they were EXPORTED in (wrong Y, wrong dimension —
     *  the roaming end ship shipped an overworld stamp into the End, tearing down its
     *  own inducer on first tick). The assembling processor knows the authoritative
     *  answer and overwrites unconditionally. */
    fun stampSeaLevel(worldY: Double, dim: String) {
        if (seaLevel != worldY || seaLevelDim != dim) {
            seaLevel = worldY
            seaLevelDim = dim
            markChangedAndSync()
        }
    }

    /** Worldgen parking (persisted): the assembling processor freezes the ship static —
     *  far from players its shipyard chunks never tick, so no BE tick, no inducer, and
     *  a dynamic hull free-falls into the void long before anyone arrives. The first
     *  REAL tick (a player is near) releases it to dynamic bobbing. */
    private var parkedForWorldgen = false

    fun parkForWorldgen() {
        parkedForWorldgen = true
        markChangedAndSync()
    }

    /** The lattice's world Y now, from [ship]'s transform. */
    private fun latticeWorldY(ship: Ship, pos: BlockPos): Double {
        val world = zoneAxis.set(pos.x + 0.5, pos.y + 0.5, pos.z + 0.5)
        return ship.transform.shipToWorld.transformPosition(world).y()
    }

    /**
     * The sea level to use now. A level captured in another dimension (the ship just jumped) is stale; until the
     * server re-captures it, both sides use the new lattice Y plus the carried [draft], so the sea never jumps at the cut.
     */
    private fun waterLine(level: Level, pos: BlockPos, ship: Ship): Double? {
        val captured = seaLevel ?: return null
        val dim = seaLevelDim ?: return captured
        if (dim == level.dimension().location().toString()) return captured
        return latticeWorldY(ship, pos) + (draft ?: 0.0)
    }

    /** Smooths the draft toward this tick's sea level − lattice Y; see [draft]. */
    private fun trackDraft(ship: Ship, pos: BlockPos, waterLine: Double) {
        val now = waterLine - latticeWorldY(ship, pos)
        val previous = draft
        draft = if (previous == null) now else previous + (now - previous) / DRAFT_SMOOTH_TICKS
    }

    fun serverTick(level: Level, pos: BlockPos, state: BlockState) {
        if (level !is ServerLevel) return
        // VS2 assembly can leave duplicate BEs ticking at this pos; one that outlives the real lattice re-adds the inducer.
        if (level.getBlockEntity(pos) !== this) return

        val curDimId = level.dimension().location().toString()
        val ship = level.getLoadedShipManagingPos(pos)

        // A stored sea level is tagged with the dimension it was captured in. First sighting →
        // adopt the current dimension. A mismatch means the ship was cross-dimension teleported,
        // so the sea level is stale: forget it and tear down the inducer so the virtual ocean
        // re-derives its level at the new world position (rebuilt below from the ship transform).
        if (seaLevel != null) {
            if (seaLevelDim == null) {
                seaLevelDim = curDimId
                markChangedAndSync()
            } else if (seaLevelDim != curDimId) {
                val carried = ship?.getAttachment(CrepusculiteLatticeForceInducer::class.java)?.takeIf { it.carriedJump }
                if (carried != null) {
                    // The jump moved the sea with the ship (exact, unlike the smoothed draft): keep it.
                    carried.carriedJump = false
                    seaLevel = carried.waterLineY
                    seaLevelDim = curDimId
                } else {
                    // [draft] stays: the sea is rebuilt below at the new lattice Y plus it.
                    seaLevel = null
                    seaLevelDim = null
                    ship?.removeAttachment(CrepusculiteLatticeForceInducer::class.java)
                }
                markChangedAndSync()
            }
        }
        // Worldgen-parked release — MUST use the all-ships lookup, not the loaded-
        // object one: a reloaded STATIC ship may never materialize a loaded ShipObject
        // (static skips the physics pipeline), and the loaded-only gate below returns
        // first, which left parked ships frozen forever after a world reload. This BE
        // ticking at all means a player is near, which is the release condition.
        if (parkedForWorldgen) {
            val anyShip = level.getShipManagingPos(pos) as? org.valkyrienskies.core.api.ships.ServerShip
            if (anyShip != null) {
                parkedForWorldgen = false
                markChangedAndSync()
                staticDebug("CrepusculiteLattice.unpark", anyShip.id, false, level, anyShip.chunkClaimDimension) // STATIC-DEBUG: strip
                anyShip.isStatic = false
            }
        }

        if (ship == null) {
            // A block in the shipyard whose ship just isn't resolved this tick is NOT a free
            // world block — its `pos` is shipyard coords (y≈128). Recording that would clobber
            // the real sea level (stamped at assembly / captured while genuinely in the world).
            if (level.isBlockInShipyard(pos)) return
            // Genuine free world block: its world Y *is* the sea level. Record so it carries
            // through assembly intact.
            val here = pos.y + 0.5
            if (seaLevel != here || seaLevelDim != curDimId || draft != null) {
                seaLevel = here
                seaLevelDim = curDimId
                draft = null
                markChangedAndSync()
            }
            return
        }

        // Analogue redstone scales the virtual fluid density; 0 density = fully disabled.
        val power = state.getValue(BlockStateProperties.POWER)
        val density = CrepusculiteLatticeBlock.densityFor(power)
        if (density <= 0.0) {
            // Deactivating clears the water line so the *next* activation re-captures it at the
            // lattice's current world position ("the water line is where the lattice activates").
            if (seaLevel != null || draft != null) {
                seaLevel = null
                seaLevelDim = null
                draft = null
                markChangedAndSync()
            }
            ship.removeAttachment(CrepusculiteLatticeForceInducer::class.java)
            return
        }

        // Prefer the pre-assembly sea level. Fall back to the ship transform only if it was never
        // captured (e.g. built directly in the shipyard), and don't lock in an implausible value
        // from a not-yet-settled transform — retry next tick instead.
        val waterLine = seaLevel ?: run {
            val world = Vector3d(pos.x + 0.5, pos.y + 0.5, pos.z + 0.5)
            ship.transform.shipToWorld.transformPosition(world)
            if (world.y() < level.minBuildHeight) return
            // Lock in (and persist) the re-derived level, tagged with this dimension, so it's
            // stable and a later cross-dimension teleport is detected as stale again. After a
            // teleport the carried draft puts the sea where the ship already floats.
            val y = world.y() + (draft ?: 0.0)
            seaLevel = y
            seaLevelDim = curDimId
            markChangedAndSync()
            y
        }

        trackDraft(ship, pos, waterLine)

        val inducer = ship.getOrPutAttachment(CrepusculiteLatticeForceInducer::class.java) {
            CrepusculiteLatticeForceInducer(waterLineY = waterLine)
        }

        // A ship can have many lattices, but only one drives the inducer + particles + entity
        // float. Authority is claimed by whichever lattice ticks first after the inducer is
        // (re)created; once set, other lattices on the same ship become passive followers. If
        // the authority lattice stops ticking (block broken, chunk unloaded) its `tickedAt`
        // timestamp goes stale and another lattice can claim — see
        // [CrepusculiteLatticeForceInducer.AUTHORITY_STALE_TICKS].
        //
        // Gate is keyed on BE *identity*, not [BlockPos]. VS2's assembly path can leave
        // multiple BE instances registered for the same shipyard position, and a pos-keyed
        // gate (`currentAuthority == blockPos`) lets every duplicate pass — each sees its own
        // pos and claims — so each emits the full particle set, scans, splashes, and floats.
        // Reference equality (`===`) picks exactly one BE; the others fall through the
        // early-return below.
        val currentAuthority = inducer.authorityHolder
        val authorityStale = currentAuthority != null && (
            currentAuthority.isRemoved ||
                level.gameTime - inducer.authorityTickedAt > CrepusculiteLatticeForceInducer.AUTHORITY_STALE_TICKS
        )
        // Owner rule: the highest lattice of the ship has authority. Equal positions (the VS2
        // duplicates) do not outrank, so the identity rule above still holds for them.
        val outranks = currentAuthority != null && currentAuthority !== this &&
            comparePos(blockPos, currentAuthority.blockPos) > 0
        if (!(currentAuthority == null || currentAuthority === this || authorityStale || outranks)) return
        inducer.authorityHolder = this
        inducer.authorityTickedAt = level.gameTime

        // Re-push the (possibly player-adjusted) sea level each tick; the inducer caches it from
        // creation, so a Shell of Tides nudge wouldn't otherwise reach the physics/particles.
        inducer.waterLineY = waterLine

        // Analogue-redstone-controlled fluid density (0 → 1500, 15 → 0).
        inducer.fluidDensity = density

        // Shared clock so the physics wave matches the client visual wave exactly.
        inducer.waveTime = level.gameTime.toDouble()

        // The physics thread can't read the level itself.
        inducer.waveIntensity = waveIntensityAt(level, pos, ship.transform.shipToWorld, inducer.waterLineY)

        // Per-block buoyancy needs the ship's solid blocks, but the Physics thread can't read the
        // world — capture them here (server thread). Throttled: scanning the ship's whole AABB is
        // O(volume) and must not run every tick.
        if (rescanCooldown-- <= 0 && shipChangedSinceScan(ship)) {
            rescanCooldown = RESCAN_INTERVAL_TICKS
            scanShipBlocks(level, ship.shipAABB)?.let { scanned ->
                inducer.setBlocks(scanned)
                shipBlocks = scanned
                exteriorBlocks = computeExterior(scanned)
                blockPrevDepth.clear()   // block set changed — restart crossing history
                colMinY.clear(); colMaxY.clear()
                var bi = 0
                while (bi < scanned.size) {
                    val k = colKey(scanned[bi], scanned[bi + 2])  // ship-local (x, z)
                    val by = scanned[bi + 1]
                    if (by < colMinY.get(k)) colMinY.put(k, by)
                    if (by > colMaxY.get(k)) colMaxY.put(k, by)
                    bi += 3
                }
            }
        }

        // Server-authoritative virtual-ocean particles, budgeted + clustered. Particles whose
        // candidate position falls inside the ship's column footprint are culled, and the
        // budget is re-spent outside the hull instead — so the visible particle count stays
        // the same regardless of where the ship sits in the ellipsoid.
        if (level.gameTime % PARTICLE_INTERVAL_TICKS == 0L) {
            val densityFactor =
                (density / CrepusculiteLatticeForceInducer.DEFAULT_FLUID_DENSITY).coerceIn(0.0, 1.0)
            emitOceanParticles(
                level, ship.shipAABB,
                ship.transform.shipToWorld, ship.transform.worldToShip,
                inducer.waterLineY, densityFactor,
            )
        }

        // Per-block splash when an exterior hull block pierces the water.
        emitSplash(level, ship, inducer.waterLineY, inducer.waveTime, inducer.waveIntensity)

        // Free-floating entities in the ship's volume bob on the virtual ocean.
        floatEntities(level, ship, inducer.waterLineY, inducer.waveTime, inducer.waveIntensity)
        floatBodies(level, ship, inducer)
    }

    /** Standalone VS bodies in the same wet sea as [floatEntities] get the buoyancy of [BodyBuoyancy]. */
    private fun floatBodies(
        level: ServerLevel,
        ship: org.valkyrienskies.core.api.ships.LoadedServerShip,
        inducer: CrepusculiteLatticeForceInducer,
    ) {
        val zone = publishedZone ?: return
        val waterLineY = inducer.waterLineY
        if (waterLineY <= LatticeOcean.bottomY(zone)) return
        val box = AABBd(
            zone.cx - zone.boundX, zone.cy - zone.ay, zone.cz - zone.boundZ,
            zone.cx + zone.boundX, Math.max(zone.cy + zone.ay, waterLineY) + GerstnerOcean.maxAmplitude, zone.cz + zone.boundZ,
        )
        val ids = level.standaloneBodyIds(box)
        if (ids.isEmpty()) return
        val bodies = level.shipObjectWorld.allBodies
        val toShip = ship.transform.worldToShip
        val wake = LatticeOcean.wakeSources(level)
        for (id in ids) {
            // A body that its own controller holds up does not sink, so the sea would only lift it away.
            if (level.bodyHoldsOwnGravity(id)) continue
            val body = bodies.getById(id) ?: continue
            val p = body.kinematics.position
            val b = body.aabb
            if (LatticeOcean.surfaceY(zone, p.x(), p.z(), wake).isNaN() || b.minY() < LatticeOcean.bottomY(zone)) continue
            if (!LatticeHullVolume.isWet(level, ship, toShip, p.x(), b.minY(), p.z())) continue
            val shapeBox = body.collisionShape?.aabb ?: continue
            BodyBuoyancy.touch(
                id,
                BodyBuoyancy.Sea(
                    waterLineY, inducer.fluidDensity, inducer.waveTime, inducer.waveIntensity,
                    inducer.dragCoefficient, inducer.angularDragCoefficient, shapeBox,
                ),
            )
        }
    }

    /**
     * Safety net: anything that falls off the ship lands on the virtual ocean instead of the void,
     * so players/mobs can get back aboard. Every tick we sweep the **whole ocean ellipse** (not
     * just the ship AABB — a jumper arcs out past the hull), and for an airborne, non-deck entity
     * whose feet dip under the Gerstner surface we *gently* arrest its descent and let it bob at
     * the surface. It is deliberately soft and additive — it damps falling and adds a small
     * submersion lift rather than slamming a velocity — and it never touches a flying/elytra/riding
     * player, so creative flight is left alone. No horizontal wave advection — the catcher never
     * pushes an entity sideways, so drifting off the ocean's edge stays possible (it just isn't
     * forced). Players are client-authoritative, so the (gentle) result is delivered with a
     * motion packet.
     *
     * While a living entity is actively floating it is given the **Crepuscular Floatation**
     * effect; if it then transitions into a gated area (onto the deck, out of the ellipse, onto
     * ground) it keeps floating for the effect's remaining [GRACE_TICKS] grace window instead of
     * dropping the instant it crosses the boundary.
     */
    private fun floatEntities(
        level: ServerLevel,
        ship: org.valkyrienskies.core.api.ships.LoadedServerShip,
        waterLineY: Double, waveTime: Double, waveIntensity: Double,
    ) {
        // The same zone as the drawn ocean and the fluid probe: ship-local extents, with the
        // ship yaw. A world-axis box gives a float area where no ocean shows on a turned ship.
        val zone = publishedZone ?: return
        val cx = zone.cx; val cy = zone.cy; val cz = zone.cz
        val ay = zone.ay
        val maxY = cy + ay
        if (waterLineY <= LatticeOcean.bottomY(zone)) return

        // Query the full ellipsoid volume (down to its floor), up past the surface so a fast
        // faller is still caught the tick it crosses the plane.
        val box = AABB(
            cx - zone.boundX, cy - ay, cz - zone.boundZ,
            cx + zone.boundX, Math.max(maxY, waterLineY) + GerstnerOcean.maxAmplitude + ENTITY_QUERY_PAD,
            cz + zone.boundZ,
        )
        val effect = EKEffects.CREPUSCULAR_FLOATATION.get()
        val toShip = ship.transform.worldToShip
        val wake = LatticeOcean.wakeSources(level)
        var catchPlayed = false

        for (entity in level.getEntities(null as Entity?, box) { it.isAlive }) {
            // Lodestar Dart: homing projectile with its own deliberate trajectory; the
            // lattice's lift + horizontal drag would steer it away from its target. The
            // fluid probe already skips non-LivingEntity, so the only remaining contact
            // surface is this float loop — exclude here.
            if (entity is org.shipwrights.enderkinesis.entity.LodestarDartEntity) continue
            if (entity.type.`is`(IMMUNE_TO_BUOYANCY)) continue

            val living = entity as? LivingEntity
            // Intentional flight/riding hard-stops floating at once (never fight creative flight);
            // also drops any lingering grace so it can't keep tugging a now-flying player.
            if ((entity is Player && (entity.isSpectator || entity.abilities.flying)) ||
                (living != null && living.isFallFlying) ||
                entity.isPassenger
            ) {
                living?.removeEffect(effect)
                continue
            }

            val ex = entity.x
            val ey = entity.y
            val ez = entity.z

            // The same water as the fluid probe: [LatticeOcean] less the dry parts of the hull.
            val feetY = entity.boundingBox.minY
            val surfaceY = LatticeOcean.surfaceY(zone, ex, ez, wake)      // NaN where the ocean has no water
            val submerged = feetY < surfaceY
            val wet = !surfaceY.isNaN() && feetY >= LatticeOcean.bottomY(zone) &&
                LatticeHullVolume.isWet(level, ship, toShip, ex, feetY, ez)
            val inRegion = submerged && wet

            // A floating entity bobs through the surface. It stays caught until it is clear of the ocean.
            val nearSurface = wet && feetY < surfaceY + CATCH_EXIT_CLEARANCE
            val wasCaught = caughtPrev.contains(entity.id)
            if (inRegion || (wasCaught && nearSurface)) caught.add(entity.id)
            if (inRegion && !wasCaught && !catchPlayed) {
                catchPlayed = true
                level.playSound(
                    null, ex, ey, ez, EKSounds.CREPUSCULITE_LATTICE_CATCH.get(), SoundSource.BLOCKS, 1f, 1f,
                )
            }

            // Top up the grace timer while actively floating. Living entities only — MobEffects
            // don't apply to items/boats/etc, which just float in-region with no grace.
            if (inRegion && living != null) {
                val cur = living.getEffect(effect)
                if (cur == null || cur.duration < GRACE_REFRESH_BELOW) {
                    living.addEffect(MobEffectInstance(effect, GRACE_TICKS, 0, false, false, true))
                }
            }

            // Float if in the region, or still inside the grace window after leaving it for a
            // gated area — but only ever push while genuinely submerged (never launch something
            // that's above the surface; grace just persists until it dips back or expires).
            val hasGrace = living != null && living.hasEffect(effect)
            if (!submerged || !(inRegion || hasGrace)) continue

            val sub = (surfaceY - feetY).coerceIn(0.0, 1.0)
            val mv = entity.deltaMovement

            if (entity is Player) {
                // Players: don't touch velocity from the server. With the [EntityMixin] /
                // [LocalPlayerMixin] water-fake in place, vanilla water travel + the
                // client-side [LocalPlayerMixin.applySwimThrust] hook own the player's
                // motion. Sending a `ClientboundSetEntityMotionPacket` every tick (which
                // is what the old override path did) snapped the client's smoothly
                // integrated velocity back to the server's stale view each tick — that
                // was the "incredible drag" feel. We still clear fall distance so a
                // long fall into the fluid doesn't deal damage on re-touching ground.
                entity.fallDistance = 0f
                continue
            }

            // Non-player: keep the original gentle bob — damp descent, small submersion
            // lift, light vertical wave bob. Capped low so items/boats can't launch.
            var by = if (mv.y < 0.0) mv.y * SINK_DAMP else mv.y
            by += RISE_PER_SUB * sub
            by += GerstnerOcean.heightAt(ex, ez, waveTime + 1.0, waveIntensity).let { next ->
                (next - GerstnerOcean.heightAt(ex, ez, waveTime, waveIntensity)) * WAVE_BOB
            }
            val vy = by.coerceIn(-MAX_SINK, MAX_RISE)
            val vx = mv.x * HORI_DRAG
            val vz = mv.z * HORI_DRAG

            if (vy == mv.y && vx == mv.x && vz == mv.z) continue   // nothing to apply
            entity.deltaMovement = Vec3(vx, vy, vz)
            entity.fallDistance = 0f
            entity.hurtMarked = true                  // tracker broadcasts the new motion
        }
        caughtPrev.clear()
        caughtPrev.addAll(caught)
        caught.clear()
    }

    /**
     * Per-exterior-block splash. A VS2 ship has no forward direction and is freely rolled, so the
     * trigger is purely world-vertical: transform each exterior block to its current world
     * position and watch its depth below the Gerstner surface. An above→below crossing (tracked
     * per stable ship-local block identity, so ship motion/rotation never aliases it) means that
     * block just pierced the water → splash, scaled by how hard it entered.
     */
    /** Returns the number of surface crossings detected (and thus splash bursts emitted) this
     *  tick. Used for diagnostic logging in [serverTick]. */
    private fun emitSplash(
        level: ServerLevel,
        ship: org.valkyrienskies.core.api.ships.LoadedServerShip,
        waterLineY: Double, waveTime: Double, waveIntensity: Double,
    ): Int {
        val ext = exteriorBlocks
        if (ext.isEmpty()) return 0
        val rng = level.random
        val w = Vector3d()
        val nrm = Vector3d()
        val wv = Vector3d()
        val shipToWorld = ship.transform.shipToWorld
        val posW = ship.transform.positionInWorld
        val vl = ship.velocity
        val om = ship.angularVelocity
        val kOx = blockPos.x; val kOy = blockPos.y; val kOz = blockPos.z
        var emits = 0
        // The Gerstner surface can only deviate from the flat waterline by at most
        // [GerstnerOcean.maxAmplitude] × intensity. Any exterior block whose world Y is more
        // than that (plus a small safety margin) above OR below the waterline can't possibly be
        // mid-crossing this tick, so the precise per-wave [GerstnerOcean.heightAt] (6 sins) is
        // overkill — we use the flat-water depth instead and skip the trig. For a typical hull
        // that's only the deck planks and keel near the water; the vast majority of hull blocks
        // (interior, far above, far below) fall outside the band and short-circuit. Per spark
        // this loop was 7% of the server thread; pre-filtering removes most of that.
        //
        // The previous-depth tracker still gets updated with the flat-water depth on the skip
        // path, so a later tick that re-enters the band sees a coherent `prev` and detects the
        // crossing correctly.
        val band = GerstnerOcean.maxAmplitude * waveIntensity + SPLASH_BAND_SAFETY

        var idx = 0
        while (idx < ext.size && emits < MAX_SPLASH_EMITS) {
            val bx = ext[idx]; val by = ext[idx + 1]; val bz = ext[idx + 2]; idx += 3

            w.set(bx + 0.5, by + 0.5, bz + 0.5)
            shipToWorld.transformPosition(w)
            val key = blockKey(bx - kOx, by - kOy, bz - kOz)
            val flatDepth = waterLineY - w.y           // > 0 → block under flat water

            if (Math.abs(flatDepth) > band) {
                // Outside the wave band — can't be crossing the surface this tick. Stash the
                // flat depth as the next-tick `prev` so a return to the band stays coherent.
                blockPrevDepth.put(key, flatDepth)
                continue
            }

            val surfaceY = waterLineY + GerstnerOcean.heightAt(w.x, w.z, waveTime, waveIntensity)
            val depth = surfaceY - w.y            // > 0 → block under the surface
            val prev = if (blockPrevDepth.containsKey(key)) blockPrevDepth.get(key) else depth
            blockPrevDepth.put(key, depth)

            if (prev <= 0.0 && depth > 0.0) {
                if (level.gameTime - lastSplashSoundTick !in 0 until SPLASH_SOUND_INTERVAL_TICKS) {
                    lastSplashSoundTick = level.gameTime
                    level.playSound(
                        null, w.x, w.y, w.z, EKSounds.CREPUSCULITE_LATTICE_SPLASH.get(), SoundSource.BLOCKS,
                        1f, SPLASH_PITCH_MIN + rng.nextFloat() * SPLASH_PITCH_SPREAD,
                    )
                }
                // The collision: how fast the block closed on the surface this tick.
                val plunge = (depth - prev).coerceAtLeast(0.0)

                // Block's own world velocity at this point: v_lin + ω × r.
                // Block's world velocity at this point: v_lin + ω × r. VS gives these in
                // blocks/SECOND; particles (and the Gerstner velocity) are blocks/TICK — convert.
                val relX = w.x - posW.x(); val relY = w.y - posW.y(); val relZ = w.z - posW.z()
                val pvx = (vl.x() + (om.y() * relZ - om.z() * relY)) * SEC_TO_TICK
                val pvy = (vl.y() + (om.z() * relX - om.x() * relZ)) * SEC_TO_TICK
                val pvz = (vl.z() + (om.x() * relY - om.y() * relX)) * SEC_TO_TICK

                // Realistic collision: relative velocity of block vs the moving water, reflected
                // about the surface. Tangential flow is preserved (the sheet runs along the wave),
                // only the closing (normal) part rebounds; the water's own motion carries it. The
                // wave angle only enters through this decomposition, so it no longer dominates.
                GerstnerOcean.normalAt(w.x, w.z, waveTime, waveIntensity, nrm)
                GerstnerOcean.velocityAt(w.x, w.z, waveTime, waveIntensity, wv)
                val rvx = pvx - wv.x; val rvy = pvy - wv.y; val rvz = pvz - wv.z
                val vn = rvx * nrm.x + rvy * nrm.y + rvz * nrm.z   // closing speed (< 0 = into water)
                // splash = water vel + tangential(rel) − R·normal(rel)
                val sX = wv.x + (rvx - vn * nrm.x) - SPLASH_RESTITUTION * vn * nrm.x
                val sY = wv.y + (rvy - vn * nrm.y) - SPLASH_RESTITUTION * vn * nrm.y
                val sZ = wv.z + (rvz - vn * nrm.z) - SPLASH_RESTITUTION * vn * nrm.z

                val nRequested = (1 + (plunge * 4.0).toInt()).coerceAtMost(SPLASH_MAX)
                // Progressive global cap: each crossing gets a share of the world-wide
                // splash bucket. As the bucket fills (lots of ships splashing at once),
                // every crossing's droplet count tapers linearly toward zero — keeps a
                // visible splash on each event rather than nuking later emitters entirely.
                val n = org.shipwrights.enderkinesis.physics.SplashBudget.allocate(nRequested)
                repeat(n) {
                    val velX = sX * SPLASH_GAIN + (rng.nextDouble() - 0.5) * SPLASH_RAND
                    val velY = sY * SPLASH_GAIN + SPLASH_BASE_UP + rng.nextDouble() * SPLASH_RAND
                    val velZ = sZ * SPLASH_GAIN + (rng.nextDouble() - 0.5) * SPLASH_RAND
                    level.sendParticles(
                        EKParticles.splash(),
                        w.x, w.y, w.z,             // the keel/water contact, not the wave crest
                        0, velX, velY, velZ, 1.0,
                    )
                }
                emits++
            }
        }
        return emits
    }

    /**
     * Is the world-space point `(wx, wy, wz)` inside the ship's column footprint? Uses the
     * per-column min/max-Y bookkeeping built during [scanShipBlocks]: the point counts as
     * "inside" when its ship-local Y falls between the lowest and highest solid block of its
     * column. That's a *column-extent* check rather than per-voxel — it culls particles
     * within the hull's external silhouette, including interior cavities, which is what we
     * want for the visual fluid (you shouldn't see the ocean inside the ship's hold). Reuses
     * the caller's [scratch] vector so the per-particle path doesn't allocate.
     */
    private fun insideShipColumn(
        worldToShip: org.joml.Matrix4dc,
        scratch: Vector3d,
        wx: Double, wy: Double, wz: Double,
    ): Boolean {
        scratch.set(wx, wy, wz)
        worldToShip.transformPosition(scratch)
        val lx = Math.floor(scratch.x).toInt()
        val lz = Math.floor(scratch.z).toInt()
        val ck = colKey(lx, lz)
        val cMax = colMaxY.get(ck)
        if (cMax == Int.MIN_VALUE) return false                 // no blocks in this column
        val cMin = colMinY.get(ck)
        val ly = Math.floor(scratch.y).toInt()
        return ly in cMin..cMax
    }

    /** Returns the total particle count this emission sent (surface clusters + deep singles), or
     *  0 if the early-out path was taken. Used for diagnostic logging in [serverTick]. */
    private fun emitOceanParticles(
        level: ServerLevel,
        box: org.joml.primitives.AABBic?,
        shipToWorld: org.joml.Matrix4dc,
        worldToShip: org.joml.Matrix4dc,
        waterLineY: Double,
        densityFactor: Double,
    ): Int {
        if (box == null || densityFactor <= 0.0) return 0

        // SHIP-LOCAL AABB extents, matching the published zone (see serverTick's zone
        // build): a world AABB balloons up to √2 on yawed ships and breathes as they
        // turn. Centre is the local centre transformed to world.
        val centreL = zoneCentre.set(
            (box.minX() + box.maxX()) * 0.5,
            (box.minY() + box.maxY()) * 0.5,
            (box.minZ() + box.maxZ()) * 0.5,
        )
        shipToWorld.transformPosition(centreL)
        val cx = centreL.x
        val cy = centreL.y
        val cz = centreL.z
        val hx = (box.maxX() - box.minX()) * 0.5
        val hz = (box.maxZ() - box.minZ()) * 0.5
        val margin = marginFor(hx, hz)
        val ax = hx + margin
        val ay = (box.maxY() - box.minY()) * 0.5 * AABB_INFLATE + AABB_MARGIN
        val az = hz + margin
        if (ax <= 0.0 || ay <= 0.0 || az <= 0.0) return 0
        // Same yaw the zone publishes — emission points rotate with the hull.
        val xAxisE = zoneAxis.set(1.0, 0.0, 0.0)
        shipToWorld.transformDirection(xAxisE)
        val yawE = Math.atan2(-xAxisE.z, xAxisE.x)
        val yc = Math.cos(yawE)
        val ys = Math.sin(yawE)

        // Skip emission unless a player is near the ocean ellipsoid (distance to the ellipsoid,
        // not its centre, so a big ship's far edge isn't wrongly culled).
        val rax = ax + PARTICLE_PLAYER_RANGE
        val ray = ay + PARTICLE_PLAYER_RANGE
        val raz = az + PARTICLE_PLAYER_RANGE
        val seen = level.players().any { p ->
            val wx = p.x - cx
            val wz = p.z - cz
            val dx = (yc * wx - ys * wz) / rax
            val dyp = (p.y - cy) / ray
            val dz = (ys * wx + yc * wz) / raz
            dx * dx + dyp * dyp + dz * dz <= 1.0
        }
        if (!seen) return 0

        val dy = (waterLineY - cy) / ay
        if (dy * dy >= 1.0) return 0 // water line above/below the ellipsoid
        val s = Math.sqrt(1.0 - dy * dy)
        val exA = ax * s
        val exZ = az * s

        // Per-emission point count: roughly one per block of ellipse circumference, scaled by
        // power-derived density, bounded above by SURFACE_POINT_CAP so a huge ship (or a ship
        // with a far-out rotated AABB) doesn't dump thousands of particles per tick on clients.
        val count = Math.round((exA + exZ).coerceIn(8.0, SURFACE_POINT_CAP) * densityFactor).toInt()
        if (count <= 0) return 0
        val rng = level.random
        // SURFACE wave-particle emission disabled — the mesh renderer (client-side) carries
        // the wave geometry & gradient now. The foam-crest particles below add the white-cap
        // highlights at the wave's peaks, which the mesh can't reproduce per-pixel without a
        // fragment shader. DEEP particles still emit below.
        val localProbe = Vector3d()
        var emitted = 0
        // Foam crests: target ~2× the original SURFACE point count, spawned only where the
        // wave's normalised height is near 1 (peak). The Gerstner heightAt call is cheap and
        // gives a deterministic crest-test so the particle count tracks visible wave energy.
        // Density was cranked up from `count / 3` so the foam reads as a continuous lacy
        // pattern on the crests rather than sparse dots.
        val foamCount = count * 2
        val foamTarget = foamCount.coerceAtLeast(4)
        val maxAmp = GerstnerOcean.maxAmplitude * 1.0           // intensity 1 at sample point
        val attemptCap = foamTarget * INSIDE_HULL_RETRY_BUDGET
        var attempts = 0
        val tangent = Vector3d()
        while (emitted < foamTarget && attempts < attemptCap) {
            attempts++
            val th = rng.nextDouble() * (2.0 * Math.PI)
            // Confine foam within the same warped shoreline the mesh renders.
            val shore = org.shipwrights.enderkinesis.physics.LatticeShore.rimWarp(
                Math.cos(th) * exA, Math.sin(th) * exZ,
                level.gameTime.toDouble(), exA, exZ,
            )
            val r = Math.pow(rng.nextDouble(), CENTER_BIAS) * shore
            val lx = exA * r * Math.cos(th)
            val lz = exZ * r * Math.sin(th)
            val px = cx + yc * lx + ys * lz
            val pz = cz - ys * lx + yc * lz
            if (insideShipColumn(worldToShip, localProbe, px, waterLineY, pz)) continue
            // Only spawn foam at points that are near a wave crest (top 25% of normalised
            // height). Wave's tangent velocity drives the foam's drift so the crest "spray"
            // follows the wave's motion.
            val h = GerstnerOcean.heightAt(px, pz, level.gameTime.toDouble(), 1.0)
            val t01 = ((h + maxAmp) / (2.0 * maxAmp)).coerceIn(0.0, 1.0)
            if (t01 < 0.75) continue
            GerstnerOcean.velocityAt(px, pz, level.gameTime.toDouble(), 1.0, tangent)
            level.sendParticles(
                EKParticles.foamCrest(),
                px, waterLineY + h, pz,
                0, tangent.x * 0.5, 0.02, tangent.z * 0.5, 1.0,
            )
            emitted++
        }

        val deepCount = count / 3
        val yTop = Math.min(waterLineY, cy + ay)
        val yBot = cy - ay
        var deepEmitted = 0
        if (yTop > yBot) {
            var deepAttempts = 0
            val deepAttemptCap = deepCount * INSIDE_HULL_RETRY_BUDGET
            while (deepEmitted < deepCount && deepAttempts < deepAttemptCap) {
                deepAttempts++
                val py = yBot + rng.nextDouble() * (yTop - yBot)
                val q = (py - cy) / ay
                val sy = Math.sqrt((1.0 - q * q).coerceAtLeast(0.0))
                if (sy <= 0.0) continue
                val r = Math.pow(rng.nextDouble(), CENTER_BIAS)
                val th = rng.nextDouble() * (2.0 * Math.PI)
                val lx = ax * sy * r * Math.cos(th)
                val lz = az * sy * r * Math.sin(th)
                val px = cx + yc * lx + ys * lz
                val pz = cz - ys * lx + yc * lz
                if (insideShipColumn(worldToShip, localProbe, px, py, pz)) continue
                level.sendParticles(
                    EKParticles.oceanDeep(),
                    px, py, pz,
                    1, 0.0, 0.0, 0.0, 0.0,
                )
                deepEmitted++
            }
        }
        return emitted * SURFACE_CLUSTER + deepEmitted
    }

    private fun scanShipBlocks(level: ServerLevel, box: org.joml.primitives.AABBic?): IntArray? {
        if (box == null) return null
        val volume = (box.maxX() - box.minX()).toLong() *
            (box.maxY() - box.minY()).toLong() *
            (box.maxZ() - box.minZ()).toLong()
        if (volume > MAX_SCAN_VOLUME) {
            return IntArray(0)
        }

        val out = it.unimi.dsi.fastutil.ints.IntArrayList()
        val cursor = BlockPos.MutableBlockPos()
        for (x in box.minX() until box.maxX()) {
            for (y in box.minY() until box.maxY()) {
                for (z in box.minZ() until box.maxZ()) {
                    if (!level.getBlockState(cursor.set(x, y, z)).isAir) {
                        out.add(x); out.add(y); out.add(z)
                    }
                }
            }
        }
        return out.toIntArray()
    }

    /** The full box read is necessary only after a block change. Mass and box show almost
     *  all changes; the forced scan finds a swap of two blocks of equal mass. */
    private fun shipChangedSinceScan(ship: org.valkyrienskies.core.api.ships.ServerShip): Boolean {
        val box = ship.shipAABB
        val mass = ship.inertiaData.mass
        val signature = if (box == null) 0L else {
            var h = box.minX().toLong()
            h = h * 31 + box.minY(); h = h * 31 + box.minZ()
            h = h * 31 + box.maxX(); h = h * 31 + box.maxY(); h = h * 31 + box.maxZ()
            h
        }
        val forced = --forcedRescanIn <= 0
        if (!forced && mass == lastScanMass && signature == lastScanBox) return false
        forcedRescanIn = FORCED_RESCAN_SCANS
        lastScanMass = mass
        lastScanBox = signature
        return true
    }

    /** Solid blocks with ≥1 empty 6-neighbour — the only ones that can ever contact the water. */
    private fun computeExterior(scanned: IntArray): IntArray {
        val ox = blockPos.x; val oy = blockPos.y; val oz = blockPos.z
        val solid = LongOpenHashSet(scanned.size / 3)
        var i = 0
        while (i < scanned.size) {
            solid.add(blockKey(scanned[i] - ox, scanned[i + 1] - oy, scanned[i + 2] - oz)); i += 3
        }
        val out = ArrayList<Int>()
        i = 0
        while (i < scanned.size) {
            val x = scanned[i]; val y = scanned[i + 1]; val z = scanned[i + 2]; i += 3
            val dx = x - ox; val dy = y - oy; val dz = z - oz
            if (!solid.contains(blockKey(dx + 1, dy, dz)) ||
                !solid.contains(blockKey(dx - 1, dy, dz)) ||
                !solid.contains(blockKey(dx, dy + 1, dz)) ||
                !solid.contains(blockKey(dx, dy - 1, dz)) ||
                !solid.contains(blockKey(dx, dy, dz + 1)) ||
                !solid.contains(blockKey(dx, dy, dz - 1))
            ) {
                out.add(x); out.add(y); out.add(z)
            }
        }
        return out.toIntArray()
    }

    /** Stable 64-bit id for a ship-local block, relative to the (fixed) lattice position. */
    private fun blockKey(dx: Int, dy: Int, dz: Int): Long {
        val a = (dx + KEY_BIAS).toLong() and KEY_MASK
        val b = (dy + KEY_BIAS).toLong() and KEY_MASK
        val c = (dz + KEY_BIAS).toLong() and KEY_MASK
        return (a shl 42) or (b shl 21) or c
    }

    /** Ship-local (x, z) → 64-bit column key (for [colMinY] / [colMaxY]). */
    private fun colKey(x: Int, z: Int): Long =
        (x.toLong() and 0xffffffffL) or (z.toLong() shl 32)

    fun onRemoved(level: Level, pos: BlockPos) {
        if (level !is ServerLevel) return
        val ship = level.getLoadedShipManagingPos(pos) ?: run {
            return
        }
        ship.getAttachment(CrepusculiteLatticeForceInducer::class.java) ?: return
        // Determine whether any OTHER lattice is still alive on the ship. The straightforward
        // proof is "is `pos` the authority and no follower has claimed in the stale window?"
        // — i.e. either we're the only lattice that's ticked recently, or no lattice has.
        //
        // Removal must NOT gate on `inducer.authorityHolder == this` — that leaves the
        // inducer wedged on the ship in two cases:
        //   1. The lattice was broken on the very first game tick after chunk load, before it
        //      had a chance to run its `serverTick` and claim authority — the holder ref was
        //      still null, the identity check failed, the inducer stayed attached, and the
        //      ship's physTick kept applying buoyancy at the last-known waterline forever
        //      (with `blocks` empty, no per-block forces, but the geode also never falls).
        //   2. Authority drifted to a follower across a tick boundary, then the *broken*
        //      lattice's reference no longer matched.
        // For a single-lattice ship like a geode either of these manifests as "I broke the
        // lattice and the ship didn't fall." The robust fix is to always drop the attachment
        // here; if a follower remains, its next `serverTick` will `getOrPutAttachment` a fresh
        // inducer and claim authority — at most one game tick of dropped buoyancy.
        ship.removeAttachment(CrepusculiteLatticeForceInducer::class.java)
        if (publishedZone != null && isActive(this) && !hasOtherActiveLattice(level, ship)) {
            level.playSound(null, pos, EKSounds.CREPUSCULITE_LATTICE_COLLAPSE.get(), SoundSource.BLOCKS, 1f, 1f)
        }
    }

    private fun hasOtherActiveLattice(level: ServerLevel, ship: org.valkyrienskies.core.api.ships.Ship): Boolean {
        var found = false
        ship.activeChunksSet.forEach { cx, cz ->
            if (found) return@forEach
            val chunk = level.chunkSource.getChunkNow(cx, cz) ?: return@forEach
            found = chunk.blockEntities.values.any {
                it is CrepusculiteLatticeBlockEntity && it !== this && !it.isRemoved && isActive(it)
            }
        }
        return found
    }

    override fun saveAdditional(tag: CompoundTag) {
        super.saveAdditional(tag)
        seaLevel?.let { tag.putDouble(NBT_SEA_LEVEL, it) }
        seaLevelDim?.let { tag.putString(NBT_SEA_LEVEL_DIM, it) }
        draft?.let { tag.putDouble(NBT_DRAFT, it) }
        if (parkedForWorldgen) tag.putBoolean(NBT_PARKED, true)
        tintRgb?.let { tag.putInt(NBT_TINT, it) }
        if (shellId != NO_SHELL_ID) tag.putLong(NBT_SHELL_ID, shellId)
    }

    override fun load(tag: CompoundTag) {
        super.load(tag)
        seaLevel = if (tag.contains(NBT_SEA_LEVEL)) tag.getDouble(NBT_SEA_LEVEL) else null
        seaLevelDim = if (tag.contains(NBT_SEA_LEVEL_DIM)) tag.getString(NBT_SEA_LEVEL_DIM) else null
        draft = if (tag.contains(NBT_DRAFT)) tag.getDouble(NBT_DRAFT) else null
        parkedForWorldgen = tag.getBoolean(NBT_PARKED)
        tintRgb = if (tag.contains(NBT_TINT)) tag.getInt(NBT_TINT) else null
        shellId = tag.getLong(NBT_SHELL_ID)
    }

    /** Sync [seaLevel] (and its capture-dimension tag) to the client so [publishZone]'s
     *  client-side path can publish a non-null zone to [LatticeRegistry] — which the mesh
     *  renderer iterates, and which the in-water mixin's same-tick answer relies on.
     *
     *  Required by [CrepusculiteLatticeMeshRenderer]. Inherited `handleUpdateTag` calls
     *  [load], which already pulls [seaLevel] / [seaLevelDim] out of the tag. */
    override fun getUpdateTag(): CompoundTag {
        val tag = CompoundTag()
        saveAdditional(tag)
        // Vanilla drops an empty update tag, so a cleared sea level would stay stale on the client.
        tag.putBoolean(NBT_SYNC, true)
        return tag
    }

    override fun getUpdatePacket(): Packet<ClientGamePacketListener>? =
        ClientboundBlockEntityDataPacket.create(this)

    companion object {

        private val IMMUNE_TO_BUOYANCY: net.minecraft.tags.TagKey<net.minecraft.world.entity.EntityType<*>> =
            net.minecraft.tags.TagKey.create(
                net.minecraft.core.registries.Registries.ENTITY_TYPE,
                org.shipwrights.enderkinesis.EnderkinesisMod.id("immune_to_lattice_buoyancy"),
            )

        private const val NBT_SEA_LEVEL = "EkSeaLevel"
        private const val NBT_SEA_LEVEL_DIM = "EkSeaLevelDim"
        private const val NBT_DRAFT = "EkDraft"
        private const val DRAFT_SMOOTH_TICKS = 40.0
        private const val NBT_PARKED = "EkParkedForWorldgen"
        private const val NBT_TINT = "EkTint"
        private const val NBT_SHELL_ID = "EkShellId"
        /** Also what an absent tag reads as. */
        const val NO_SHELL_ID = 0L
        private const val NBT_SYNC = "EkSync"

        private const val RESCAN_INTERVAL_TICKS = 40
        /** Each scan opportunity (one for each tick after the interval) counts. About 60 s. */
        private const val FORCED_RESCAN_SCANS = 1200

        private fun isActive(be: CrepusculiteLatticeBlockEntity): Boolean =
            be.blockState.getValue(BlockStateProperties.POWER) < CrepusculiteLatticeBlock.OFF_POWER

        /** Order by Y, then X, then Z. The highest lattice has authority on a ship. */
        fun comparePos(a: BlockPos, b: BlockPos): Int = when {
            a.y != b.y -> a.y.compareTo(b.y)
            a.x != b.x -> a.x.compareTo(b.x)
            else -> a.z.compareTo(b.z)
        }
        private const val MAX_SCAN_VOLUME = 2_000_000L

        /** Fixed wave intensity (blocks of crest-to-trough amplitude) in Ygann's Abyss — the
         *  dimension has no terrain to derive intensity from, so the depth-based calc isn't
         *  meaningful here. 0.3 reads as a gentle, ever-present chop instead of either a flat
         *  pond (intensity 0) or full-storm (intensity 1). */
        private const val YGANN_ABYSS_WAVE_INTENSITY = 0.3
        private const val CLIENT_INTENSITY_REFRESH_TICKS = 10L

        // 21-bit-per-axis packing for stable per-block keys, biased so offsets from the lattice
        // stay non-negative. Safe because the scan volume cap keeps any axis span < 2^21.
        private const val KEY_BIAS = 1 shl 20
        private const val KEY_MASK = (1L shl 21) - 1L
        // Vertical only: the depth of the ocean below the ship.
        private const val AABB_INFLATE = 1.4
        /** Water ring beyond the hull (blocks). Sized so the inward-only coastline
         *  wobble (LatticeShore.AMP_BLOCKS) plus the fade band never eat into the
         *  hull's own waterline. */
        private const val AABB_MARGIN = 18.0

        // At sqrt(2) - 1 times the larger half-extent, each corner term is at most 1/2, so the box fits.
        private const val CORNER_FIT_FACTOR = 0.41421356237
        private const val MARGIN_BISECT_STEPS = 40

        /**
         * Water ring beyond the hull on all sides: [AABB_MARGIN], plus the smallest extra that puts the hull box
         * corners inside the ellipse that lies [AABB_MARGIN] inside the rim. Server and client get the same value.
         */
        private fun footprintMargin(hx: Double, hz: Double): Double {
            var lo = 0.0
            var hi = CORNER_FIT_FACTOR * maxOf(hx, hz)
            repeat(MARGIN_BISECT_STEPS) {
                val mid = (lo + hi) * 0.5
                if (cornersFit(hx, hz, mid)) hi = mid else lo = mid
            }
            return AABB_MARGIN + hi
        }

        private fun cornersFit(hx: Double, hz: Double, extra: Double): Boolean {
            val fx = hx / (hx + extra)
            val fz = hz / (hz + extra)
            return fx * fx + fz * fz <= 1.0
        }

        /** Extra height (blocks) above the ocean added to the entity query box. */
        private const val ENTITY_QUERY_PAD = 2.0
        /** Downward velocity retained per tick while submerged — soft catch, not a wall. */
        private const val SINK_DAMP = 0.78
        /** Upward accel per tick at full submersion (small — beats gravity only just). */
        private const val RISE_PER_SUB = 0.09
        /** Fraction of the per-tick surface delta a floater follows (gentle vertical bob). */
        private const val WAVE_BOB = 0.5
        /** Clamp on rise/sink speed (blocks/tick): low rise so nothing launches; some dive room. */
        private const val MAX_RISE = 0.12
        private const val MAX_SINK = 0.5
        /** Horizontal-velocity retention each tick — light drift drag, no wave advection. */
        private const val HORI_DRAG = 0.95
        /** Grace period (ticks) an entity keeps floating after leaving the ocean region. */
        private const val GRACE_TICKS = 60
        /** Re-apply the grace effect once its remaining duration drops below this (limits spam). */
        private const val GRACE_REFRESH_BELOW = 50

        /** Don't emit unless a player is within this range of the ocean ellipsoid. */
        private const val PARTICLE_PLAYER_RANGE = 96.0
        /** Emit cadence (server ticks). Bumped from 3 → 5 to reduce client-side particle load
         *  on larger naturally-spawned ships (roaming end ship etc.). */
        private const val PARTICLE_INTERVAL_TICKS = 5L
        /** Radial exponent for placement: 0.5 = uniform area, higher = denser toward the ship. */
        private const val CENTER_BIAS = 1.1
        /** Surface particles per emission point (one packet) and their spread (blocks).
         *  Cluster size dropped from 4 → 2 — halves surface particles per tick. */
        private const val SURFACE_CLUSTER = 2
        /** Cap on particle "points" sampled along the surface ellipse per emission. Lowered
         *  from 120 → 60: large ships (an end-ship-sized hull is ≈ 40 here) no longer push
         *  hundreds of surface particles each emit. */
        private const val SURFACE_POINT_CAP = 60.0
        /** Retry budget multiplier per particle. When a candidate position lands inside the
         *  ship's column footprint we re-roll until we find an outside slot; the upper bound
         *  on attempts is `target_count × this`. 4 means up to 75% of the ellipsoid can be
         *  inside-hull before we start dropping particles — comfortable margin for any
         *  reasonably-shaped ship. */
        private const val INSIDE_HULL_RETRY_BUDGET = 4

        /** Max splash droplets from one column crossing, and total splash spawns per tick.
         *  Bumped well past the original "very light" tuning: each hull-crossing now spawns up
         *  to 14 droplets (was 5), and the per-tick emit cap is back near the pre-trim 48 to
         *  let a wide bobbing hull broadcast spray across its full water-line front. */
        private const val SPLASH_MAX = 14
        private const val MAX_SPLASH_EMITS = 48

        /** Safety margin (blocks) added to the wave-amplitude band that [emitSplash] uses to
         *  decide which exterior blocks need the precise (expensive) `heightAt` sample vs which
         *  can short-circuit on flat-water depth. Sized to absorb sub-tick ship motion and one
         *  tick of wave drift; any block more than this far outside the band can't reach the
         *  surface this tick even at full ship velocity. */
        private const val SPLASH_BAND_SAFETY = 2.0
        /** One splash sound for each lattice in this interval, for all the blocks that cross. */
        private const val SPLASH_SOUND_INTERVAL_TICKS = 10L
        private const val SPLASH_PITCH_MIN = 0.9f
        private const val SPLASH_PITCH_SPREAD = 0.2f
        /** Height above the surface (blocks) at which a caught entity is out of the ocean. */
        private const val CATCH_EXIT_CLEARANCE = 1.0

        /** VS world velocities are per-second; particles are per-tick (20 tps). */
        private const val SEC_TO_TICK = 1.0 / 20.0

        /** Splash = reflected relative velocity (block vs moving water) about the surface. */
        private const val SPLASH_RESTITUTION = 1.0   // closing speed bounce (1 = elastic)
        private const val SPLASH_GAIN = 1.0          // overall scale of the ejected velocity
        private const val SPLASH_BASE_UP = 0.08      // small lift so spray clears the surface
        private const val SPLASH_RAND = 0.12
    }
}
