package org.shipwrights.enderkinesis.item

import dev.architectury.event.events.common.LifecycleEvent
import dev.architectury.event.events.common.TickEvent
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.level.Level
import org.shipwrights.enderkinesis.registry.EKItems
import org.shipwrights.enderkinesis.util.ShipDeleteListener
import org.shipwrights.enderkinesis.util.onServerLevelPostTick
import org.valkyrienskies.core.api.ships.LoadedServerShip
import org.valkyrienskies.core.api.ships.ServerShip
import org.valkyrienskies.core.impl.game.ships.ShipInertiaDataImpl
import org.valkyrienskies.core.internal.ships.VsiServerShip
import org.valkyrienskies.mod.common.assembly.ShipAssembler
import org.valkyrienskies.mod.common.assembly.VSAssemblyEvents
import org.valkyrienskies.mod.common.dimensionId
import org.valkyrienskies.mod.common.getShipManagingPos
import org.valkyrienskies.mod.common.shipObjectWorld
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.core.api.VsBeta

/** Server-side application of Staff-of-Density mass changes.
 *
 *  VS2's public API only reads the mass, so [ShipInertiaDataImpl] changes it. Mass added at
 *  the centre of mass scales the mass but not the rotation feel.
 *
 *  Per-ship state is persisted in a [DensityAttachment] saved on the ServerShip — VS2
 *  serialises attachments alongside the ship, so the multiplier survives world reload. */
@OptIn(GameTickOnly::class, VsBeta::class)
object DensityManager : ShipDeleteListener {

    const val MIN_MULTIPLIER: Double = 0.5
    const val MAX_MULTIPLIER: Double = 2.0
    /** Within reach: ship's nearest world point ≤ this many blocks from the player. */
    const val INTERACTION_RANGE: Double = 64.0
    private const val INTERACTION_RANGE_SQ: Double = INTERACTION_RANGE * INTERACTION_RANGE
    private const val DISCOVER_INTERVAL_TICKS = 100

    /** Read the current multiplier (1.0 if never set). Used by the BEGIN packet to
     *  initialise the client's drag accumulator so a tiny mouse motion doesn't reset
     *  a previously-set value. */
    fun getCurrentMultiplier(ship: LoadedServerShip): Double {
        val att = ship.getAttachment(DensityAttachment::class.java) ?: return 1.0
        return att.currentMultiplier
    }

    /** Ships with a multiplier that is not 1.0. Server thread only. */
    private val activeShips = LongOpenHashSet()
    private var discoverCountdown = 0

    fun init() {
        onServerLevelPostTick(TickEvent.ServerLevelTick(::reconcileLevel))
        VSAssemblyEvents.beforeCopy.on { event -> event.shipAssembledFrom?.let(::removeExtraMass) }
        LifecycleEvent.SERVER_STOPPED.register { _ -> activeShips.clear() }
    }

    override fun onShipDeleted(server: MinecraftServer, ship: ServerShip) {
        activeShips.remove(ship.id)
    }

    /** The staff must be in a hand, and the ship in the dimension and in reach of the player. */
    fun targetFor(player: ServerPlayer, shipId: Long): LoadedServerShip? {
        if (!player.isHolding(EKItems.STAFF_OF_DENSITY.get())) return null
        val level = player.serverLevel()
        val ship = level.shipObjectWorld.loadedShips.getById(shipId) ?: return null
        if (ship.chunkClaimDimension != level.dimensionId || !isReachable(player, ship)) return null
        return ship
    }

    /** Apply a new multiplier to the ship. Returns false on a validation failure. */
    fun commitMultiplier(player: ServerPlayer, shipId: Long, requestedMultiplier: Double): Boolean {
        // NaN passes `coerceIn` and makes the ship mass NaN.
        if (!requestedMultiplier.isFinite()) return false
        val ship = targetFor(player, shipId) ?: return false
        val att = ship.getAttachment(DensityAttachment::class.java) ?: DensityAttachment().apply {
            appliedExtraMass = 0.0
        }
        att.currentMultiplier = requestedMultiplier.coerceIn(MIN_MULTIPLIER, MAX_MULTIPLIER)
        ship.setAttachment(att)
        activeShips.add(ship.id)
        return reconcile(ship, att)
    }

    /**
     * ShipAssemblerDensityMixin: VS2 made a ship from [ctx]'s blocks. VS2 loads it and sends its mass to physics in this
     * same tick, possibly after [reconcileLevel], so the two ships get their extra mass here.
     */
    @JvmStatic
    fun onAssembled(level: ServerLevel, ctx: ShipAssembler.AssembleContext) {
        val source = level.getShipManagingPos(ctx.fromCenter) ?: return
        val sourceAtt = source.density() ?: return
        reconcile(source, sourceAtt)
        if (sourceAtt.currentMultiplier == 1.0) return
        val pieceAtt = sourceAtt.forPiece()
        (ctx.ship as VsiServerShip).setAttachmentBeforeLoad(pieceAtt)
        activeShips.add(ctx.ship.id)
        reconcile(ctx.ship, pieceAtt)
    }

    /**
     * VS2 clamps the ship mass at zero while it removes the moved blocks, and a light ship reaches zero too early.
     * [onAssembled] or [reconcileLevel] adds the extra mass again.
     */
    private fun removeExtraMass(ship: ServerShip) {
        val att = ship.density() ?: return
        val inertia = ship.inertiaData as? ShipInertiaDataImpl ?: return
        if (att.appliedExtraMass.isNaN() || att.appliedExtraMass == 0.0) return
        inertia.addMassAtCenter(-att.appliedExtraMass)
        att.appliedExtraMass = 0.0
        activeShips.add(ship.id)
    }

    private fun ServerShip.density(): DensityAttachment? =
        (this as VsiServerShip).getAttachmentBeforeLoad(DensityAttachment::class.java)

    // At the end of the level tick, before VS2 builds its physics frame at the end of the
    // server tick. A fixed offset on a ship that lost blocks gives zero or negative mass.
    private fun reconcileLevel(level: ServerLevel) {
        val ships = level.shipObjectWorld.loadedShips
        val dim = level.dimensionId
        if (level.dimension() == Level.OVERWORLD && --discoverCountdown <= 0) {
            discoverCountdown = DISCOVER_INTERVAL_TICKS
            for (ship in level.shipObjectWorld.loadedShips) {
                val att = ship.getAttachment(DensityAttachment::class.java) ?: continue
                if (att.currentMultiplier != 1.0 || att.appliedExtraMass.isNaN()) activeShips.add(ship.id)
            }
        }
        if (activeShips.isEmpty()) return
        val iter = activeShips.iterator()
        while (iter.hasNext()) {
            val id = iter.nextLong()
            val ship = ships.getById(id) ?: continue
            if (ship.chunkClaimDimension != dim) continue
            val att = ship.getAttachment(DensityAttachment::class.java)
            if (att == null) {
                iter.remove()
                continue
            }
            reconcile(ship, att)
            if (att.currentMultiplier == 1.0) iter.remove()
        }
    }

    /** Makes the added mass equal to `blockMass * (multiplier - 1)` for the present block mass. */
    private fun reconcile(ship: ServerShip, att: DensityAttachment): Boolean {
        val inertia = ship.inertiaData as? ShipInertiaDataImpl ?: return false
        if (att.appliedExtraMass.isNaN()) {
            att.appliedExtraMass = att.originalMass * (att.currentMultiplier - 1.0)
        }
        val delta = extraMassChange(inertia.mass, att.appliedExtraMass, att.currentMultiplier) ?: return false
        if (delta == 0.0) return true
        inertia.addMassAtCenter(delta)
        att.appliedExtraMass += delta
        return true
    }

    private fun isReachable(player: ServerPlayer, ship: LoadedServerShip): Boolean {
        val px = player.x
        val py = player.y
        val pz = player.z
        // Use the ship's world AABB to find the nearest in-bound point — long ships
        // shouldn't fail the range test just because their CoM is far.
        val aabb = ship.worldAABB
        val nx = px.coerceIn(aabb.minX(), aabb.maxX())
        val ny = py.coerceIn(aabb.minY(), aabb.maxY())
        val nz = pz.coerceIn(aabb.minZ(), aabb.maxZ())
        val dx = nx - px
        val dy = ny - py
        val dz = nz - pz
        return (dx * dx + dy * dy + dz * dz) <= INTERACTION_RANGE_SQ
    }
}
