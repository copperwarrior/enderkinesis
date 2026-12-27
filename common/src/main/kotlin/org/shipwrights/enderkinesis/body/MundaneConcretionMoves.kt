package org.shipwrights.enderkinesis.body

import org.shipwrights.enderkinesis.util.staticDebug // STATIC-DEBUG: strip
import net.minecraft.core.BlockPos
import net.minecraft.nbt.CompoundTag
import net.minecraft.server.level.ServerLevel
import org.joml.Matrix3d
import org.joml.Quaterniond
import org.joml.Vector3d
import org.shipwrights.enderkinesis.util.ShipBlockMove
import org.shipwrights.enderkinesis.util.ShipMoveListener
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.bodies.ServerBaseVsBody
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.assembly.VSAssemblyEvents
import org.valkyrienskies.mod.common.dimensionId
import org.valkyrienskies.mod.common.shipObjectWorld

private const val CARRIED_KEY = "enderkinesis:mundane_concretions"
private const val CARRIED_IDS = "Ids"

/** Ship-to-ship moves (split, fracture, weld). [org.shipwrights.enderkinesis.util.ShipMoves] calls this before VS2 removes the old cells. */
object MundaneConcretionMoves : ShipMoveListener {
    override fun onShipBlocksMoved(level: ServerLevel, move: ShipBlockMove) {
        val map = MundaneConcretions.inVsDim(level.dimensionId) ?: return
        val turn = Matrix3d()
        for (data in map.values) {
            if (data.free || data.hostShipId != move.fromShipId) continue
            val hosts = MundaneConcretions.hostProbe(level, data.anyHost)
            val p = data.inHost
            turn.set(data.inHostRot)
            val moved = countTouchingHosts(p.x, p.y, p.z, turn) { x, y, z -> move.contains(x, y, z) }
            val staying = countTouchingHosts(p.x, p.y, p.z, turn) { x, y, z -> !move.contains(x, y, z) && hosts.test(x, y, z) }
            if (!followsMovedHost(moved, staying)) continue
            MundaneConcretions.moveToShip(
                level, data, move.toShipId, move.mapPoint(Vector3d(p)), move.mapRotation(Quaterniond(data.inHostRot)),
            )
        }
    }
}

/** World-to-ship assembly. The new ship starts unturned, so the paste centres give the exact world-to-shipyard shift. */
@OptIn(GameTickOnly::class, VsBeta::class)
fun registerMundaneConcretionAssembly() {
    VSAssemblyEvents.beforeCopy.on { event ->
        if (event.shipAssembledFrom != null) return@on
        val map = MundaneConcretions.inVsDim(event.level.dimensionId) ?: return@on
        val min = event.minPos
        val max = event.maxPos
        val ids = ArrayList<Long>()
        val turn = Matrix3d()
        for (data in map.values) {
            if (data.free || data.hostShipId != NO_SHIP) continue
            val hosts = MundaneConcretions.hostProbe(event.level, data.anyHost)
            val p = data.inHost
            if (p.x < min.x() - 1 || p.y < min.y() - 1 || p.z < min.z() - 1) continue
            if (p.x > max.x() + 2 || p.y > max.y() + 2 || p.z > max.z() + 2) continue
            turn.set(data.inHostRot)
            val moved = countTouchingHosts(p.x, p.y, p.z, turn) { x, y, z -> BlockPos(x, y, z) in event.blockPositions }
            val staying = countTouchingHosts(p.x, p.y, p.z, turn) { x, y, z ->
                BlockPos(x, y, z) !in event.blockPositions && hosts.test(x, y, z)
            }
            if (followsMovedHost(moved, staying)) ids.add(data.bodyId)
        }
        if (ids.isNotEmpty()) event.tempData[CARRIED_KEY] = CompoundTag().apply { putLongArray(CARRIED_IDS, ids.toLongArray()) }
    }
    VSAssemblyEvents.onPasteBeforeBlocksAreLoaded.on { event ->
        if (event.oldShip != null) return@on
        val ship = event.newShip ?: return@on
        val ids = event.tempData[CARRIED_KEY]?.getLongArray(CARRIED_IDS) ?: return@on
        val (from, to) = event.centerPosition
        for (id in ids) {
            val data = MundaneConcretions.get(event.level, id) ?: continue
            if (data.free || data.hostShipId != NO_SHIP) continue
            val hosts = MundaneConcretions.hostProbe(event.level, data.anyHost)
            val inShip = Vector3d(data.inHost).add(to.x() - from.x(), to.y() - from.y(), to.z() - from.z())
            MundaneConcretions.moveToShip(event.level, data, ship.id, inShip, Quaterniond(data.inHostRot))
            // Static bodies do not follow a joint; the weld comes on the next tick.
            (event.level.shipObjectWorld.allBodies.getById(id) as? ServerBaseVsBody)?.let {
                staticDebug("MundaneMoves.paste shipId=${ship.id}", id, false, event.level, it.dimension) // STATIC-DEBUG: strip
                it.isStatic = false
            }
        }
    }
}
