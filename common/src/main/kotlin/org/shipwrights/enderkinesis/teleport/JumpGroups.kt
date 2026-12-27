package org.shipwrights.enderkinesis.teleport

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongArrayList
import net.minecraft.server.level.ServerLevel
import org.shipwrights.enderkinesis.body.NO_SHIP
import org.shipwrights.enderkinesis.body.crepusculights
import org.shipwrights.enderkinesis.body.greatChainNative
import org.shipwrights.enderkinesis.vine.loadedWoggakVines
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.dimensionId
import org.valkyrienskies.mod.common.shipObjectWorld

/** The most ships that one jump moves; a larger linked group may not jump. Bodies that are not ships do not count. */
const val JUMP_GROUP_CAP = 64

private val NO_LINKS = LongArray(0)

/** Adds the undirected link [a]-[b] to [out]; a world end (null or [NO_SHIP]) or a loop adds nothing. */
fun putShipLink(out: Long2ObjectOpenHashMap<LongArrayList>, a: Long?, b: Long?) {
    if (a == null || a == NO_SHIP || b == null || b == NO_SHIP || a == b) return
    (out.get(a) ?: LongArrayList().also { out.put(a, it) }).add(b)
    (out.get(b) ?: LongArrayList().also { out.put(b, it) }).add(a)
}

/** The native Great Chains and Woggak Vines of [level] with a ship at each end, put in [out]. */
@OptIn(GameTickOnly::class)
fun putChainAndVineLinks(level: ServerLevel, out: Long2ObjectOpenHashMap<LongArrayList>) {
    for (c in level.greatChainNative.chains.values) putShipLink(out, c.anchorA?.shipId, c.anchorB?.shipId)
    for (vine in level.loadedWoggakVines?.vines.orEmpty()) {
        val start = vine.start.point?.takeIf { !vine.start.released && it.joint == null }?.shipId ?: continue
        val end = vine.end.point?.takeIf { !vine.end.released && it.joint == null }?.shipId ?: continue
        putShipLink(out, start, end)
    }
}

/**
 * The ship-to-ship links of [level] that make ships jump together: chains and vines of [putChainAndVineLinks], and
 * Crepusculight lamps on a native chain that no block holds.
 */
@OptIn(GameTickOnly::class)
private fun jumpLinks(level: ServerLevel): Long2ObjectOpenHashMap<LongArrayList> {
    val out = Long2ObjectOpenHashMap<LongArrayList>()
    putChainAndVineLinks(level, out)
    val chains = level.greatChainNative.chains
    for (lamp in level.crepusculights.lamps) {
        for (m in lamp.minis) {
            if (m.released) continue
            val c = chains[m.target] ?: continue
            val a = c.anchorA?.shipId
            val b = c.anchorB?.shipId
            // A block end splits the chain, so its lamps stay on the side that holds them.
            if (a == NO_SHIP || b == NO_SHIP) continue
            putShipLink(out, lamp.shipId, a)
            putShipLink(out, lamp.shipId, b)
        }
    }
    return out
}

/** True when a linked ship can jump with its group. */
fun canJoinJump(loaded: Boolean, sameDimension: Boolean, isStatic: Boolean): Boolean =
    loaded && sameDimension && !isStatic

/**
 * The jump group of ship [shipId]: its VS joint group widened by chains and vines to loaded, dynamic ships of
 * [level]. A link to a ship that cannot jump splits at the jump. Null when the group has more ships than [JUMP_GROUP_CAP].
 */
@OptIn(GameTickOnly::class)
fun ServerLevel.widenedJumpGroup(shipId: Long): WidenedJumpGroup? {
    val world = shipObjectWorld
    val links = jumpLinks(this)
    val dimension = dimensionId
    return widenJumpGroup(
        shipId, JUMP_GROUP_CAP,
        jointGroup = { DimensionJumps.jumpGroup(this, it) },
        links = { links.get(it)?.toLongArray() ?: NO_LINKS },
        canJump = { id ->
            val ship = world.loadedShips.getById(id)
            canJoinJump(ship != null, ship?.chunkClaimDimension == dimension, ship?.isStatic == true)
        },
        isShip = { world.allShips.getById(it) != null },
    )
}
