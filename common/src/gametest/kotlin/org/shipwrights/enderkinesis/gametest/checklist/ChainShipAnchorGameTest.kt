// TEMPORARY checklist GameTests: delete when the chain-anchor investigation is closed
@file:OptIn(GameTickOnly::class, VsBeta::class)

package org.shipwrights.enderkinesis.gametest.checklist

import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.gametest.framework.GameTest
import net.minecraft.gametest.framework.GameTestHelper
import net.minecraft.world.level.GameType
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.phys.Vec3
import org.joml.Vector3d
import org.shipwrights.enderkinesis.body.GreatChainAnchorRef
import org.shipwrights.enderkinesis.block.stapleFrame
import org.shipwrights.enderkinesis.body.GreatChainNative
import org.shipwrights.enderkinesis.body.greatChainLayPitch
import org.shipwrights.enderkinesis.body.NO_SHIP
import org.shipwrights.enderkinesis.body.NativeGreatChain
import org.shipwrights.enderkinesis.body.greatChainNative
import org.shipwrights.enderkinesis.gametest.gameTestFail
import org.shipwrights.enderkinesis.registry.EKBlocks
import org.shipwrights.enderkinesis.spell.voxelsLoaded
import org.shipwrights.enderkinesis.teleport.jumpSplitLink
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.chains.ChainAttachmentState
import org.valkyrienskies.core.api.ships.ServerShip
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.core.api.world.ServerShipWorld
import org.valkyrienskies.mod.common.assembly.ShipAssembler
import org.valkyrienskies.mod.common.dimensionId
import org.valkyrienskies.mod.common.shipObjectWorld
import org.valkyrienskies.mod.common.vsCore

/**
 * Great Chain ends on a ship: a VS2 split moves the end with its anchor, and a same-dimension teleport carries a chain
 * whose ends both go, or splits it at the middle link when one end stays. A [CHAIN-FREE-DEBUG] line names each free.
 */
class ChainShipAnchorGameTest {

    /** Both anchors on one ship, moved 2 blocks in its dimension: the whole chain goes with the ship. */
    @GameTest(template = SPAN, batch = "ck_chain_teleport", timeoutTicks = TIMEOUT)
    fun sameDimensionTeleportKeepsBothAnchors(helper: GameTestHelper) = Scene(helper, Case.BOTH_ENDS_GO).run()

    /** A world anchor and a ship anchor; the ship moves 2 blocks: the chain splits at its middle link, the end link holds. */
    @GameTest(template = SPAN, batch = "ck_chain_teleport_one", timeoutTicks = TIMEOUT)
    fun sameDimensionTeleportOfOneEndSplitsAtMiddle(helper: GameTestHelper) = Scene(helper, Case.ONE_END_GOES).run()

    /** No teleport: one ship of two pieces that do not touch. If VS2 splits it, the chain end follows the anchor. */
    @GameTest(template = SPAN, batch = "ck_chain_split", timeoutTicks = TIMEOUT)
    fun disconnectedShipKeepsBothAnchors(helper: GameTestHelper) = Scene(helper, Case.SPLIT).run()

    /** No teleport: both anchors on one ship with a keel under the span; the chain's sag rests on its own hull. */
    @GameTest(template = SPAN, batch = "ck_chain_sag_hull", timeoutTicks = TIMEOUT)
    fun chainSagOnOwnHullHolds(helper: GameTestHelper) = Scene(helper, Case.SAG_ON_HULL).run()

    /** As [chainSagOnOwnHullHolds], with the keel one cell lower: the lay starts clear, and the sag settles on the keel. */
    @GameTest(template = SPAN, batch = "ck_chain_sag_low_hull", timeoutTicks = TIMEOUT)
    fun chainSagOnLowHullHolds(helper: GameTestHelper) = Scene(helper, Case.SAG_ON_LOW_HULL).run()

    /** The c11 tear: the keel at Y-1 with the 12-link lay that tore, forced by the plan slack. */
    @GameTest(template = SPAN, batch = "ck_chain_sag_hull_12", timeoutTicks = TIMEOUT)
    fun chainSagOnOwnHullTwelveLinksHolds(helper: GameTestHelper) = Scene(helper, Case.SAG_ON_HULL_12).run()

    private enum class Case(val pieces: Int, val teleport: Boolean, val bothOnShip: Boolean) {
        BOTH_ENDS_GO(1, true, true), ONE_END_GOES(1, true, false), SPLIT(2, false, false), SAG_ON_HULL(1, false, true),
        SAG_ON_LOW_HULL(1, false, true), SAG_ON_HULL_12(1, false, true),
    }

    private class Scene(private val helper: GameTestHelper, private val case: Case) {
        private val level = helper.level
        private val westAnchors = ArrayList<BlockPos>()
        private val shipCells = HashSet<BlockPos>()
        private val ids = ArrayList<Long>()
        private val nodes = ArrayList<Int>()
        private val refs = ArrayList<Pair<GreatChainAnchorRef?, GreatChainAnchorRef?>>()
        private lateinit var ship: ServerShip
        private lateinit var watcher: TestPlayer
        private lateinit var known: Set<Long>
        private val before = Vector3d()

        fun run() {
            TestPlayer.removeLeftovers(level.server)
            for (i in 0 until case.pieces) {
                val z = FIRST_Z + i * Z_STEP
                val west = wallAnchor(helper, BlockPos(WEST_X, Y, z), Direction.EAST)
                westAnchors.add(west)
                val anchor = wallAnchor(helper, BlockPos(WEST_X + SPAN_BLOCKS, Y, z), Direction.WEST)
                shipCells.add(anchor)
                shipCells.add(anchor.east())
                if (case.bothOnShip) {
                    shipCells.add(west)
                    shipCells.add(west.west())
                }
                if (case == Case.BOTH_ENDS_GO) {
                    // A rail beside the span joins both anchors into one hull, clear of the hanging chain.
                    for (x in WEST_X - 1..WEST_X + SPAN_BLOCKS + 1) frameCell(BlockPos(x, Y, z + RAIL_DZ))
                    frameCell(BlockPos(WEST_X - 1, Y, z + 1))
                    frameCell(BlockPos(WEST_X + SPAN_BLOCKS + 1, Y, z + 1))
                }
                if (case == Case.SAG_ON_HULL || case == Case.SAG_ON_HULL_12) {
                    for (x in WEST_X - 1..WEST_X + SPAN_BLOCKS + 1) frameCell(BlockPos(x, Y - 1, z))
                }
                if (case == Case.SAG_ON_LOW_HULL) {
                    frameCell(BlockPos(WEST_X - 1, Y - 1, z))
                    frameCell(BlockPos(WEST_X + SPAN_BLOCKS + 1, Y - 1, z))
                    for (x in WEST_X - 1..WEST_X + SPAN_BLOCKS + 1) frameCell(BlockPos(x, Y - 2, z))
                }
            }
            ship = ShipAssembler.assembleToShipFull(level, shipCells, 1.0).ship
            ship.isStatic = true
            val eye = helper.absolutePos(BlockPos(WEST_X + SPAN_BLOCKS / 2, Y + 4, FIRST_Z))
            watcher = TestPlayer.join(level, Vec3.atCenterOf(eye), "anchor", GameType.CREATIVE)
            helper.startSequence()
                .thenWaitUntil { if (!ship.voxelsLoaded()) gameTestFail("ship voxels not loaded") }
                .thenWaitUntil {
                    val loaded = level.shipObjectWorld.loadedShips.getById(ship.id) ?: gameTestFail("the ship is not loaded")
                    if (loaded.bodyId == null) gameTestFail("the loaded ship has no physics body yet")
                }
                .thenExecute(::link)
                .thenWaitUntil {
                    ids.firstOrNull { !GreatChainNative.hasRecord(level, it) }?.let { gameTestFail("chain $it tore or was replaced before it settled") }
                    if (ids.any { !active(level, it) }) gameTestFail("a chain never became active")
                }
                .thenIdle(SETTLE_TICKS)
                .thenExecute { if (case.teleport) teleport() }
                .thenIdle(HOLD_TICKS)
                .thenExecute(::check)
                .thenExecute { watcher.leave() }
                .thenSucceed()
        }

        private fun frameCell(cell: BlockPos) {
            helper.setBlock(cell, Blocks.STONE)
            shipCells.add(helper.absolutePos(cell))
        }

        private fun shipAnchors(): List<BlockPos> {
            val box = ship.shipAABB ?: gameTestFail("the ship has no block box")
            val anchor = EKBlocks.GREAT_CHAIN_ANCHOR.get()
            val out = ArrayList<BlockPos>()
            // shipAABB max is exclusive.
            for (x in box.minX() until box.maxX()) for (y in box.minY() until box.maxY()) for (z in box.minZ() until box.maxZ()) {
                val pos = BlockPos(x, y, z)
                if (level.getBlockState(pos).`is`(anchor)) out.add(pos)
            }
            return out
        }

        private fun link() {
            val found = shipAnchors()
            if (case.bothOnShip) {
                if (found.size != 2) gameTestFail("the ship holds ${found.size} of 2 anchors")
                linkPair(found.minBy { it.x }, found.maxBy { it.x }, if (case == Case.SAG_ON_HULL_12) twelveLinkSlack(found) else 1.0)
                return
            }
            if (found.size != case.pieces) gameTestFail("the ship holds ${found.size} of ${case.pieces} anchors before the link (split early?)")
            val sorted = found.sortedBy { it.z }
            for (i in 0 until case.pieces) linkPair(westAnchors[i], sorted[i])
        }

        /** The slack at which the fewest links for this hook-to-hook gap is [FORCED_LINKS]; one ship, scale 1. */
        private fun twelveLinkSlack(anchors: List<BlockPos>): Double {
            val (a, b) = anchors.map { stapleFrame(it, level.getBlockState(it)).hook }
            return (FORCED_LINKS + 0.5) * greatChainLayPitch / a.distance(b)
        }

        private fun linkPair(a: BlockPos, b: BlockPos, slack: Double = 1.0) {
            linkOrFail(level, a, b, slack)
            val (id, links) = GreatChainNative.chainBetween(level, a, b) ?: gameTestFail("no record between $a and $b")
            if (case == Case.SAG_ON_HULL_12 && links != FORCED_LINKS) gameTestFail("the plan laid $links links, not $FORCED_LINKS")
            val rec = level.greatChainNative.chains[id] ?: gameTestFail("no record $id")
            ids.add(id)
            refs.add(rec.anchorA to rec.anchorB)
        }

        private fun teleport() {
            known = level.greatChainNative.chains.keys.toSet()
            for (id in ids) {
                val live = GreatChainNative.liveChain(level, id) ?: gameTestFail("chain $id has no live VS chain before the teleport (torn while it settled?)")
                nodes.add(live.status.nodeCount)
            }
            val loaded = level.shipObjectWorld.loadedShips.getById(ship.id) ?: gameTestFail("the ship is not loaded at the teleport")
            val t = loaded.transform
            before.set(t.positionInWorld)
            val data = vsCore.newShipTeleportData(
                newPos = Vector3d(t.positionInWorld).sub(TELEPORT_WEST, 0.0, 0.0),
                newRot = t.shipToWorldRotation,
                newDimension = level.dimensionId,
                newPosInShip = t.positionInShip,
            )
            vsCore.teleportShip(level.shipObjectWorld as ServerShipWorld, loaded, data)
        }

        private fun check() {
            if (case.teleport) {
                val moved = level.shipObjectWorld.allShips.getById(ship.id)?.transform?.positionInWorld?.distance(before)
                if (moved == null || moved < TELEPORT_WEST / 2) gameTestFail("the ship did not move (moved $moved)")
            }
            val faults = when (case) {
                Case.BOTH_ENDS_GO -> listOfNotNull(carried(refs[0]))
                Case.ONE_END_GOES -> listOfNotNull(splitAtMiddle(refs[0], nodes[0]))
                Case.SPLIT, Case.SAG_ON_HULL, Case.SAG_ON_LOW_HULL, Case.SAG_ON_HULL_12 -> ids.indices.mapNotNull { held(ids[it]) }
            }
            if (faults.isNotEmpty()) gameTestFail(faults.joinToString("; "))
        }

        private fun newRecords(): List<NativeGreatChain> = level.greatChainNative.chains.values.filter { it.chainId.value !in known }

        /** One new record with the same two refs and the same node count, both pins attached. */
        private fun carried(want: Pair<GreatChainAnchorRef?, GreatChainAnchorRef?>): String? {
            val fresh = newRecords()
            if (ids.any { GreatChainNative.hasRecord(level, it) }) return "the old record stayed: the chain did not go with the ship"
            val rec = fresh.singleOrNull() ?: return "expected 1 carried record, found ${fresh.size}"
            if (rec.anchorA != want.first || rec.anchorB != want.second) return "carried anchors ${rec.anchorA}/${rec.anchorB}, want ${want.first}/${want.second}"
            val s = GreatChainNative.liveChain(level, rec.chainId.value)?.status ?: return "carried ${rec.chainId.value}: no live VS chain"
            if (s.nodeCount != nodes[0]) return "carried chain has ${s.nodeCount} nodes, had ${nodes[0]}"
            return pins(rec.chainId.value, s.startAttachment, s.endAttachment, s.hasSnapped)
        }

        /** Two new pieces cut at jumpSplitLink: the world half keeps the world anchor, the ship half keeps the ship anchor. */
        private fun splitAtMiddle(want: Pair<GreatChainAnchorRef?, GreatChainAnchorRef?>, n: Int): String? {
            if (ids.any { GreatChainNative.hasRecord(level, it) }) return "the old record stayed: the chain did not split"
            val fresh = newRecords()
            if (fresh.size != 2) return "expected 2 pieces, found ${fresh.size}"
            val worldRef = listOfNotNull(want.first, want.second).singleOrNull { it.shipId == NO_SHIP } ?: return "no world anchor in $want"
            val shipRef = listOfNotNull(want.first, want.second).singleOrNull { it.shipId != NO_SHIP } ?: return "no ship anchor in $want"
            val stay = fresh.singleOrNull { listOfNotNull(it.anchorA, it.anchorB) == listOf(worldRef) } ?: return "no world piece: ${describe(fresh)}"
            val go = fresh.singleOrNull { listOfNotNull(it.anchorA, it.anchorB) == listOf(shipRef) } ?: return "no ship piece: ${describe(fresh)}"
            val link = jumpSplitLink(n)
            val got = listOf(stay, go).map { GreatChainNative.liveChain(level, it.chainId.value)?.status?.nodeCount ?: -1 }.sorted()
            val wanted = listOf(link + 1, n - link - 1).sorted()
            if (got != wanted) return "pieces of $got nodes, want $wanted (cut at link $link of ${n - 1})"
            for (rec in listOf(stay, go)) {
                val s = GreatChainNative.liveChain(level, rec.chainId.value)?.status ?: return "${rec.chainId.value}: no live VS chain"
                if (s.hasSnapped) return "${rec.chainId.value} snapped after the split: links ${s.brokenLinks}"
            }
            return null
        }

        private fun held(id: Long): String? {
            val rec = level.greatChainNative.chains[id] ?: return "$id: record gone (torn or rebuilt)"
            val anchor = EKBlocks.GREAT_CHAIN_ANCHOR.get()
            val ends = listOfNotNull(rec.anchorA, rec.anchorB)
            // A split moves the ship end to a new ship, so its ref follows rather than stays equal.
            if (ends.size != 2 || ends.any { !level.getBlockState(it.pos).`is`(anchor) }) return "$id: anchors=${rec.anchorA}/${rec.anchorB}"
            val s = GreatChainNative.liveChain(level, id)?.status ?: return "$id: no live VS chain"
            return pins(id, s.startAttachment, s.endAttachment, s.hasSnapped)
        }

        private fun pins(id: Long, start: ChainAttachmentState, end: ChainAttachmentState, snapped: Boolean): String? {
            val ok = !snapped && start == ChainAttachmentState.ATTACHED && end == ChainAttachmentState.ATTACHED
            return if (ok) null else "$id: pins=$start/$end snapped=$snapped ships=${level.shipObjectWorld.allShips.size}"
        }

        private fun describe(records: List<NativeGreatChain>): String =
            records.joinToString { "${it.chainId.value}=${it.anchorA?.pos}/${it.anchorB?.pos}" }
    }

    private companion object {
        const val WEST_X = 3
        const val Y = 12
        const val FIRST_Z = 1

        /** Two blocks apart, so the pieces do not touch, not even at an edge or corner. */
        const val Z_STEP = 3
        const val SPAN_BLOCKS = 10

        /** The rail row is two cells to the side of the chain, joined to the anchor stones by one cell each. */
        const val RAIL_DZ = 2

        /** The link count of the c11 lay that tore over the keel. */
        const val FORCED_LINKS = 12
        const val SETTLE_TICKS = 40

        /** Several GreatChainNative check periods (10 ticks), VS2 split grace timers and the jump arrival wait. */
        const val HOLD_TICKS = 100

        /** Toward the west anchor, so a one-end chain goes slack. */
        const val TELEPORT_WEST = 2.0
        const val TIMEOUT = 600
    }
}
