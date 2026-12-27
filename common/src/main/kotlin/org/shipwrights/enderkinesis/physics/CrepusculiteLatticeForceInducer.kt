package org.shipwrights.enderkinesis.physics

import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonValue
import com.fasterxml.jackson.databind.JsonNode
import org.joml.Matrix4dc
import org.joml.Vector3d
import org.shipwrights.enderkinesis.blockentity.CrepusculiteLatticeBlockEntity
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.ships.PhysShip
import org.valkyrienskies.core.api.ships.ShipPhysicsListener
import org.valkyrienskies.core.api.world.PhysLevel
import java.io.DataInput
import java.io.DataOutput
import java.io.IOException
import kotlin.math.abs
import org.valkyrienskies.core.api.util.PhysTickOnly

/**
 * Per-block Archimedes — fractional submersion makes the water surface a soft ramp instead of
 * a step, which (with submersion-scaled drag) is what keeps the ship from bouncing. Force-at-
 * position follows vstuffcontinued's thruster pattern (`blockCenter − transform.positionInShip`).
 */
@OptIn(VsBeta::class, PhysTickOnly::class)
class CrepusculiteLatticeForceInducer(
    /** World-space Y of the virtual sea surface (lattice world Y when this was created). */
    var waterLineY: Double = 0.0,
    /** Virtual fluid density (kg/m³). Water is 1000; default heavier so ships ride high. */
    var fluidDensity: Double = DEFAULT_FLUID_DENSITY,
    /**
     * Linear-velocity drag (N per m/s) applied per submerged block, opposing the ship's *linear*
     * world velocity at the block's position — co-located with buoyancy so it damps heave and
     * horizontal translation. Strong by default: the buoyancy spring is very stiff, so it must be
     * near-critically damped or the explicit physics step pumps energy and the ship oscillates
     * apart.
     */
    var dragCoefficient: Double = 500.0,
    /**
     * Drag (N per m/s) applied per submerged block against that block's *rotational* point velocity
     * `ω × r` (i.e. the part of its motion that comes from the ship rotating, not translating).
     * The torque from this term is what damps roll/pitch/yaw, and decoupling it from
     * [dragCoefficient] lets us crank angular damping without also overdamping translation. Higher
     * default than the linear coefficient — the lattice fluid is meant to feel rotationally sticky.
     */
    var angularDragCoefficient: Double = 5000.0,
    /**
     * Depth (m) over which a block goes from "touching the surface" to "fully displacing". Larger
     * = softer, lower-stiffness buoyancy that is far easier to damp (and rides a touch deeper).
     */
    var submergeRamp: Double = 5.0,
) : ShipPhysicsListener {

    /** Ship-local block coords as x,y,z triples; set on the server thread. */
    @Volatile private var blocks: IntArray = IntArray(0)

    /**
     * World game time (ticks), pushed from the server thread by the lattice block entity. The
     * client visual uses `level.getGameTime()` directly; both feed [GerstnerOcean] so the wave the
     * player sees and the wave that lifts the ship are the same field at the same instant.
     */
    var waveTime: Double = 0.0

    /** Depth-driven wave intensity (0..1), pushed from the server thread (it can read the heightmap). */
    var waveIntensity: Double = 1.0

    /** Which lattice block entity "owns" this inducer — i.e. is responsible for driving its
     *  state + emitting particles + floating entities. A ship can have many lattices, but only
     *  the authoritative one runs that work; the rest skip. Null = no authority yet (next
     *  lattice to tick claims it). Transient — reclaimed on restart.
     *
     *  Identity, not [BlockPos]: VS2's assembly path can leave **multiple BE instances at the
     *  same shipyard position** registered with the chunk's ticker list, all ticking every
     *  game tick. A [BlockPos]-keyed gate (`currentAuthority == ourPos`) lets every duplicate
     *  pass — they each see their own pos and claim — and each emits the full particle set,
     *  scans, splashes, and floats. Keying on the BE reference (`===`) instead means exactly
     *  one instance wins, every other duplicate falls through the gate's early-return, and the
     *  per-tick work runs once. (Cost: a strong reference to one BE for as long as the inducer
     *  lives — but the BE is already pinned in the chunk's ticker list, and a removed-BE
     *  reference is detected via [net.minecraft.world.level.block.entity.BlockEntity.isRemoved]
     *  in the staleness check, so authority recovers on the next tick rather than hanging on a
     *  dead instance.) */
    @Transient var authorityHolder: CrepusculiteLatticeBlockEntity? = null

    /** World gameTime of the authority lattice's last tick. If a follower sees this hasn't
     *  advanced in {@link AUTHORITY_STALE_TICKS} ticks, the authority is presumed dead (block
     *  broken, chunk unloaded, etc.) and the follower may claim authority. */
    @Transient var authorityTickedAt: Long = Long.MIN_VALUE

    fun setBlocks(packed: IntArray) {
        blocks = packed
    }

    /**
     * Set by [carryAcrossJump]: the water line is already right for the new level (the sea moved exactly with the
     * ship). The lattice adopts it as its new sea level instead of deriving one. Transient, server thread.
     */
    @Transient var carriedJump = false

    /**
     * A cross-dimension jump moves the ship by [dy] in world height and its blocks to a new shipyard claim, shifted by
     * ([dx], [dyBlocks], [dz]). Until the lattice ticks in the new level, the old water line and block list would put
     * the sea at the old height and the buoyancy points hundreds of blocks off: carry both. Server thread.
     */
    fun carryAcrossJump(dy: Double, dx: Int, dyBlocks: Int, dz: Int) {
        carriedJump = true
        waterLineY += dy
        if (dx == 0 && dyBlocks == 0 && dz == 0) return
        val old = blocks
        blocks = IntArray(old.size) { i -> old[i] + when (i % 3) { 0 -> dx; 1 -> dyBlocks; else -> dz } }
    }

    // Physics thread only: ship-local box of [blocks], kept for the block array it was found from.
    private var boundsOf: IntArray? = null
    private val bounds = IntArray(6)

    private fun boundsFor(blocks: IntArray): IntArray {
        if (blocks === boundsOf) return bounds
        bounds.fill(Int.MAX_VALUE, 0, 3); bounds.fill(Int.MIN_VALUE, 3, 6)
        var i = 0
        while (i < blocks.size) {
            for (a in 0..2) {
                bounds[a] = minOf(bounds[a], blocks[i + a])
                bounds[a + 3] = maxOf(bounds[a + 3], blocks[i + a])
            }
            i += 3
        }
        boundsOf = blocks
        return bounds
    }

    // The lowest world Y of a block centre in the box: each axis takes the end that the Y row of [s2w] makes lowest.
    private fun lowestCentreY(s2w: Matrix4dc, b: IntArray): Double {
        fun low(m: Double, lo: Int, hi: Int): Double = m * ((if (m >= 0.0) lo else hi) + 0.5)
        return low(s2w.m01(), b[0], b[3]) + low(s2w.m11(), b[1], b[4]) + low(s2w.m21(), b[2], b[5]) + s2w.m31()
    }

    override fun physTick(physShip: PhysShip, physLevel: PhysLevel) {
        if (physShip.isStatic || physShip.mass <= 0.0) return
        if (fluidDensity <= 0.0) return            // disabled (redstone 15)
        // One read of each field that the server thread writes.
        val blocks = this.blocks
        val waveTime = this.waveTime
        val waveIntensity = this.waveIntensity
        val waterLineY = this.waterLineY
        val blockCount = blocks.size / 3
        if (blockCount == 0) return
        val gravity = physLevel.aerodynamicUtils.getAtmosphereForDimension(physLevel.dimension).third

        val transform = physShip.transform
        val s2w = transform.shipToWorld
        val com = transform.positionInShip
        // Block-sourced scale³ multiplier — keeps ship-lengths-per-second
        // constant across Staff-of-Scales settings against VS2's scale²
        // cross-section drag.
        val s1 = transform.shipToWorldScaling.x()
        val hostScale = s1 * s1 * s1

        // Block half-height in world units = `0.5 * s1` — a hard-coded `0.5` reports a
        // half-submerged block on a 2× ship as fully submerged (world-Y bottom is 0.5 below
        // centre, not 1.0). `submergeRamp` is also a block-unit depth, so it scales by `s1`
        // for partial buoyancy to span the same fraction of the scaled block.
        val blockHalfHeight = 0.5 * s1
        val scaledSubmergeRamp = submergeRamp * s1

        // heightAt cannot pass this: each wave gives at most a·I + ½a²k·I² ≤ (a + ½a²k)·max(I, I²).
        val intensity = abs(waveIntensity)
        val crestY = waterLineY + GerstnerOcean.maxAmplitude * maxOf(intensity, intensity * intensity) + CREST_EPSILON
        if (lowestCentreY(s2w, boundsFor(blocks)) - blockHalfHeight >= crestY) return

        // Centre of mass in world space, plus the ship's world linear/angular velocity, so each
        // block's local point velocity v_p = v + ω × (blockWorld − comWorld) can be damped.
        val comWorld = Vector3d(com.x(), com.y(), com.z())
        s2w.transformPosition(comWorld)
        val vel = physShip.velocity
        val omega = physShip.angularVelocity

        var submerged = 0
        var i = 0
        val world = Vector3d()
        while (i < blocks.size) {
            val cx = blocks[i] + 0.5
            val cy = blocks[i + 1] + 0.5
            val cz = blocks[i + 2] + 0.5
            i += 3

            // A block above every crest gets frac 0; skip it before the transform and the wave sum.
            if (s2w.m01() * cx + s2w.m11() * cy + s2w.m21() * cz + s2w.m31() - blockHalfHeight >= crestY) continue
            world.set(cx, cy, cz)
            s2w.transformPosition(world)

            // The water line follows the Gerstner surface at this block's world XZ — the exact
            // same field the visual particles ride (shared params + game time = perfectly synced).
            val surfaceY = waterLineY + GerstnerOcean.heightAt(world.x, world.z, waveTime, waveIntensity)
            // Softened submersion ramp (lower stiffness -> dampable). Both block half-height
            // and ramp depth scale with `s1` so a scaled block submerges across the same
            // fraction of its own size as a unit block does.
            val frac = ((surfaceY - (world.y - blockHalfHeight)) / scaledSubmergeRamp).coerceIn(0.0, 1.0)
            if (frac <= 0.0) continue
            submerged++

            // Split this block's point velocity into the ship's linear part and the part driven by
            // rotation (`ω × r`); drag each with its own coefficient so angular damping can be
            // stronger than linear without changing how translation feels.
            val rwx = world.x - comWorld.x
            val rwy = world.y - comWorld.y
            val rwz = world.z - comWorld.z
            val rotX = omega.y() * rwz - omega.z() * rwy
            val rotY = omega.z() * rwx - omega.x() * rwz
            val rotZ = omega.x() * rwy - omega.y() * rwx

            // Buoyancy up + linear drag + angular drag, all applied at this block position.
            // Scaled by host ship's scale (block-sourced output grows with the block).
            val dLin = -dragCoefficient * frac * hostScale
            val dAng = -angularDragCoefficient * frac * hostScale
            val force = Vector3d(
                vel.x() * dLin + rotX * dAng,
                fluidDensity * gravity * frac * hostScale + vel.y() * dLin + rotY * dAng,
                vel.z() * dLin + rotZ * dAng,
            )
            // VS2 queues these two objects with no copy, so each call needs new ones.
            val rel = Vector3d(cx - com.x(), cy - com.y(), cz - com.z())
            physShip.applyWorldForceToBodyPos(force, rel)
        }
    }

    /**
     * Saves only the state the lattice pushes, so the ship floats from its first physics frame
     * after a load. The tuning fields keep their defaults, so a tuning change reaches old ships.
     */
    @JsonValue
    fun saveBytes(): ByteArray = AttachmentIo.encode { Serializer.serialize(this, it) }

    object Serializer {
        private const val FORMAT = 1

        fun serialize(attachment: CrepusculiteLatticeForceInducer, output: DataOutput) {
            output.writeInt(FORMAT)
            output.writeDouble(attachment.waterLineY)
            output.writeDouble(attachment.fluidDensity)
            output.writeDouble(attachment.waveTime)
            output.writeDouble(attachment.waveIntensity)
            AttachmentIo.writeIntArray(output, attachment.blocks)
        }

        // No blocks = inert until the lattice ticks.
        fun deserialize(input: DataInput): CrepusculiteLatticeForceInducer =
            try {
                require(input.readInt() == FORMAT) { "unknown format" }
                val inducer = CrepusculiteLatticeForceInducer(
                    waterLineY = input.readDouble(),
                    fluidDensity = input.readDouble(),
                )
                inducer.waveTime = input.readDouble()
                inducer.waveIntensity = input.readDouble()
                val blocks = AttachmentIo.readIntArray(input)
                require(blocks.size % 3 == 0) { "block array is not x,y,z triples" }
                inducer.blocks = blocks
                inducer
            } catch (e: IOException) {
                AttachmentIo.warnDropped(CrepusculiteLatticeForceInducer::class.java, e)
                CrepusculiteLatticeForceInducer()
            } catch (e: IllegalArgumentException) {
                AttachmentIo.warnDropped(CrepusculiteLatticeForceInducer::class.java, e)
                CrepusculiteLatticeForceInducer()
            }
    }

    companion object {
        @JvmStatic
        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        fun fromSave(node: JsonNode): CrepusculiteLatticeForceInducer =
            AttachmentIo.decode(node, CrepusculiteLatticeForceInducer::class.java, { CrepusculiteLatticeForceInducer() }, Serializer::deserialize)

        /** kg/m³ of virtual fluid (water = 1000). The maximum density the lattice produces — the
         *  redstone signal scales [fluidDensity] from 0 up to this. */
        const val DEFAULT_FLUID_DENSITY = 1100.0

        /** Ticks of silence from the authority lattice (no `serverTick` refresh) before a
         *  follower may claim authority. Sized to comfortably exceed normal per-tick scheduling
         *  jitter while still recovering quickly from a broken / chunk-unloaded authority. */
        const val AUTHORITY_STALE_TICKS = 40L

        // Covers float rounding between the crest bound and heightAt.
        private const val CREST_EPSILON = 1.0e-6
    }
}
