package org.shipwrights.enderkinesis.vine

import net.minecraft.server.level.ServerLevel
import org.shipwrights.enderkinesis.teleport.DimensionJump
import org.shipwrights.enderkinesis.teleport.DimensionJumpListener
import org.shipwrights.enderkinesis.teleport.JumpSide
import org.shipwrights.enderkinesis.teleport.jumpSplitLink
import org.valkyrienskies.core.api.chains.ServerChain
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.shipObjectWorld

/**
 * Woggak Vines at a dimension jump, as the native Great Chains: a vine whose held ends all jump goes along. A vine
 * that a block, a ship that stays or another vine still holds splits at its middle link, one half in each dimension.
 */
@OptIn(GameTickOnly::class)
object VineJumps : DimensionJumpListener {

    override fun beforeJump(jump: DimensionJump) {
        val level = jump.source
        val data = level.loadedWoggakVines ?: return
        if (data.vines.isEmpty()) return
        for (vine in data.vines.toList()) {
            val start = jump.sideOf(vine.start)
            val end = jump.sideOf(vine.end)
            if (start != JumpSide.GOES && end != JumpSide.GOES) continue
            val chain = level.shipObjectWorld.allChains.getById(vine.chain) ?: continue
            val status = chain.status
            val nodes = status.nodeCount
            if (nodes < 2) continue
            val positions = DoubleArray(nodes * 3)
            if (chain.copyNodePositions(positions) != nodes) continue
            val rest = status.paidLength().takeIf { it.isFinite() && it > 0 } ?: (vine.spacing * (nodes - 1))
            val fine = level.fineNodes(vine, positions, nodes)
            if (start == JumpSide.STAYS || end == JumpSide.STAYS) {
                level.splitForJump(data, vine, chain, fine, rest, start == JumpSide.GOES, jump)
            } else {
                level.carryForJump(data, vine, fine, rest, jump)
            }
        }
    }

    private fun DimensionJump.sideOf(anchor: WoggakVineAnchor): JumpSide {
        val point = anchor.point
        return when {
            anchor.released || point == null -> JumpSide.FREE
            point.joint == null && moves(point.shipId) -> JumpSide.GOES
            else -> JumpSide.STAYS
        }
    }

    /** Where [point] of a jumping ship is after the move. */
    private fun DimensionJump.shifted(point: VinePoint?): VinePoint? =
        point?.let { VinePoint(shifts.mapBlock(it.block), shifts.mapPoint(it.shipId, it.local), it.shipId, it.joint) }

    private fun ServerLevel.carryForJump(data: WoggakVineData, vine: WoggakVine, positions: DoubleArray, rest: Double, jump: DimensionJump) {
        val nodes = positions.size / 3
        val moved = jump.move.applyNodes(positions, nodes)
        val start = vine.start.point.takeIf { !vine.start.released }
        val end = vine.end.point.takeIf { !vine.end.released }
        val credit = vine.reelCredit
        removeForJump(data, vine)
        jump.onArrival { dest -> dest.arriveFromJump(vine, moved, 0 until nodes, rest, jump.shifted(start), jump.shifted(end), vine.id, credit, vine.thinning) }
    }

    private fun ServerLevel.splitForJump(
        data: WoggakVineData, vine: WoggakVine, chain: ServerChain, positions: DoubleArray, rest: Double, startGoes: Boolean,
        jump: DimensionJump,
    ) {
        val nodes = positions.size / 3
        val link = jumpSplitLink(nodes)
        val restPerLink = rest / (nodes - 1)
        val stayRun = if (startGoes) link + 1 until nodes else 0..link
        val goRun = if (startGoes) 0..link else link + 1 until nodes
        val parts = vine.parts
        val chainNodes = (nodes - 1) / parts + 1
        val velocities = fineVelocities(vine, chain, chainNodes)
        val stayThinning = data.thinningAt(vine, (stayRun.first + parts - 1) / parts)
        val goThinning = data.thinningAt(vine, (goRun.first + parts - 1) / parts)
        val stayRest = restPerLink * (stayRun.last - stayRun.first)
        removeForJump(data, vine)
        // The staying half keeps the id, so the joints on its nodes stay with it.
        val stay = addPiece(
            positions, velocities, stayRun, stayRest,
            start = if (startGoes) null else vine.start, end = if (startGoes) vine.end else null,
            fromBreak = vine.fromBreak, dropsOnFade = vine.dropsOnFade, spacing = vine.spacing, id = vine.id, width = vine.width,
        )
        stay?.thinning = stayThinning
        val pieces = if (stay == null) emptyList() else listOf(splitPiece(stayRun, stay, stayRest))
        for (pair in data.repointSplit(vine.id, null, pieces)) pair.restoreContacts(this)
        val goPoint = (if (startGoes) vine.start else vine.end).point
        val moved = jump.move.applyNodes(positions, nodes)
        val goRest = restPerLink * (goRun.last - goRun.first)
        val goId = newVineId()
        jump.onArrival { dest ->
            if (startGoes) dest.arriveFromJump(vine, moved, goRun, goRest, jump.shifted(goPoint), null, goId, 0.0, goThinning)
            else dest.arriveFromJump(vine, moved, goRun, goRest, null, jump.shifted(goPoint), goId, 0.0, goThinning)
        }
    }

    /** The vine leaves this level; a vine joined to it lets go when it finds the target gone. */
    private fun ServerLevel.removeForJump(data: WoggakVineData, vine: WoggakVine) {
        if (!shipObjectWorld.deleteChain(vine.chain)) LOG.warn("Woggak Vine {} was already removed", vine.chain.value)
        data.remove(vine)
        data.reels.remove(vine.id)
        data.throws.remove(vine.id)
        data.anchorsDirty = true
        data.jointsDirty = true
        data.setDirty()
    }

    @Suppress("LongParameterList") // One piece of a vine: its nodes, its run, its two ends, its id, its credit and its drawn width.
    private fun ServerLevel.arriveFromJump(
        vine: WoggakVine, positions: DoubleArray, run: IntRange, rest: Double, start: VinePoint?, end: VinePoint?, id: Long,
        credit: Double, thinning: Int,
    ): Boolean {
        val piece = addPiece(
            positions, null, run, rest, start?.let(::WoggakVineAnchor), end?.let(::WoggakVineAnchor),
            fromBreak = vine.fromBreak, dropsOnFade = vine.dropsOnFade, spacing = vine.spacing, id = id, width = vine.width,
        )
        if (piece == null) LOG.warn("Woggak Vine {} did not come back after a dimension jump", vine.id)
        piece?.reelCredit = credit
        piece?.thinning = thinning
        return true
    }
}
