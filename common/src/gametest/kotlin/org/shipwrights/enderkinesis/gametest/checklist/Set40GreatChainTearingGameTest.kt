// TEMPORARY checklist GameTests: delete when the set is signed off
@file:OptIn(GameTickOnly::class, VsBeta::class)

package org.shipwrights.enderkinesis.gametest.checklist

import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.gametest.framework.GameTest
import net.minecraft.gametest.framework.GameTestHelper
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.InteractionHand
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.level.GameType
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.block.state.properties.AttachFace
import net.minecraft.world.level.block.state.properties.BlockStateProperties
import net.minecraft.world.phys.Vec3
import org.joml.Vector3d
import org.shipwrights.enderkinesis.body.GreatChainMining
import org.shipwrights.enderkinesis.body.GreatChainNative
import org.shipwrights.enderkinesis.body.GreatChains
import org.shipwrights.enderkinesis.body.NativeGreatChain
import org.shipwrights.enderkinesis.body.greatChainNative
import org.shipwrights.enderkinesis.body.nativeLinkKey
import org.shipwrights.enderkinesis.gametest.gameTestFail
import org.shipwrights.enderkinesis.registry.EKBlocks
import org.shipwrights.enderkinesis.spell.voxelsLoaded
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.chains.ChainLifecycle
import org.valkyrienskies.core.api.ships.ServerShip
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.core.api.event.RegisteredListener
import org.valkyrienskies.core.api.util.PhysTickOnly
import org.valkyrienskies.core.api.world.PhysLevel
import org.valkyrienskies.mod.common.assembly.ShipAssembler
import org.valkyrienskies.mod.common.dimensionId
import org.valkyrienskies.mod.common.shipObjectWorld
import org.valkyrienskies.mod.api.vsApi

/**
 * Sets 40/41: Great Chain tearing. Each test has its own batch, so the new records after a tear are this test's pieces.
 * Not here: which link or pin VS tears is VS's choice, so a torn pin, the refused-split retry and a real save/reload
 * are not forced.
 */
class Set40GreatChainTearingGameTest {

    @GameTest(template = SPAN, batch = "ck40_span", timeoutTicks = SPAN_HOLD_TICKS + SETTLE_TIMEOUT)
    fun fortyBlockSpanHoldsFiveMinutes(helper: GameTestHelper) {
        val level = helper.level
        val a = wallAnchor(helper, BlockPos(SPAN_WEST_X, SPAN_Y, MID_Z), Direction.EAST)
        val b = wallAnchor(helper, BlockPos(SPAN_WEST_X + SPAN_BLOCKS, SPAN_Y, MID_Z), Direction.WEST)
        linkOrFail(level, a, b)
        val (id, _) = GreatChainNative.chainBetween(level, a, b) ?: gameTestFail("no chain record between the anchors")
        val meter = ChainMeter(level, id, "40-block span")
        var start = 0L
        var torn: String? = null
        helper.startSequence()
            .thenWaitUntil { if (!active(level, id)) gameTestFail("the chain never became active") }
            .thenExecute { start = level.gameTime }
            .thenWaitUntil {
                meter.sample()
                torn = torn ?: tearOf(level, id) ?: if (chainItems(level, spanBox(helper)) > 0) "a link dropped" else null
                if (torn == null && level.gameTime - start < SPAN_HOLD_TICKS) gameTestFail("holding")
            }
            .thenExecute { meter.log() }
            .thenExecute { torn?.let { gameTestFail("the 40-block span tore after ${level.gameTime - start} ticks: $it") } }
            .thenSucceed()
    }

    /** A ship anchor pulled far away tears the chain: one link drops per cut, and no piece still joins the two anchors. */
    @GameTest(template = SPAN, batch = "ck40_pull", timeoutTicks = PULL_TIMEOUT)
    fun pullTearDropsOneLinkPerCut(helper: GameTestHelper) = PullTear(helper, chains = 1).run()

    /** More chains than tear in one tick (the per-tick cap is 4) all tear, with the same drop rule. */
    @GameTest(template = SPAN, batch = "ck40_multi", timeoutTicks = PULL_TIMEOUT)
    fun everyChainTornInOneTickIsCut(helper: GameTestHelper) = PullTear(helper, chains = MULTI_CHAINS).run()

    /** Creative mining takes the link with no drop. */
    @GameTest(template = SPAN, batch = "ck40_mine_creative", timeoutTicks = MINE_TIMEOUT)
    fun creativeMiningCutsOneLinkWithNoDrop(helper: GameTestHelper) = MineLink(helper, GameType.CREATIVE, wantDrops = 0).run()

    /** Survival mining with the right tool takes exactly that link and drops one Great Chain. */
    @GameTest(template = SPAN, batch = "ck40_mine_survival", timeoutTicks = MINE_TIMEOUT)
    fun survivalMiningDropsExactlyThatLink(helper: GameTestHelper) = MineLink(helper, GameType.SURVIVAL, wantDrops = 1).run()

    /** Mines the middle link through the C2S packet handler: START, then one CONTINUE each tick, as the client sends. */
    private class MineLink(private val helper: GameTestHelper, private val mode: GameType, private val wantDrops: Int) {
        private val level = helper.level
        private lateinit var miner: TestPlayer
        private lateinit var known: Set<Long>
        private var id = 0L
        private var links = 0
        private var key = 0L
        private var hits = 0

        fun run() {
            val a = wallAnchor(helper, BlockPos(PULL_WEST_X, PULL_Y, MID_Z), Direction.EAST)
            val b = wallAnchor(helper, BlockPos(PULL_WEST_X + PULL_SPAN, PULL_Y, MID_Z), Direction.WEST)
            linkOrFail(level, a, b)
            GreatChainNative.chainBetween(level, a, b)?.let { (i, n) -> id = i; links = n } ?: gameTestFail("no chain record")
            helper.startSequence()
                .thenWaitUntil { if (!active(level, id)) gameTestFail("the chain never became active") }
                .thenIdle(SETTLE_TICKS)
                .thenExecute(::start)
                .thenWaitUntil {
                    if (!GreatChainNative.hasRecord(level, id)) return@thenWaitUntil
                    if (hits++ > MAX_HITS) return@thenWaitUntil
                    GreatChainMining.mine(miner.player, key, GreatChainMining.CONTINUE)
                    gameTestFail("mining, hit $hits")
                }
                .thenExecute(::check)
                .thenSucceed()
        }

        private fun start() {
            known = level.greatChainNative.chains.keys.toSet()
            val link = links / 2
            key = nativeLinkKey(id, link)
            val centre = GreatChainNative.linkCentre(level, id, link) ?: gameTestFail("no centre for link $link")
            // Eye one block to the side of the link, well inside the mining reach.
            miner = TestPlayer.join(level, Vec3(centre.x, centre.y - EYE_HEIGHT, centre.z + 1.0), "miner", mode)
            miner.player.setItemInHand(InteractionHand.MAIN_HAND, ItemStack(Items.NETHERITE_PICKAXE))
            GreatChainMining.mine(miner.player, key, GreatChainMining.START)
        }

        private fun check() {
            try {
                if (GreatChainNative.hasRecord(level, id)) gameTestFail("the link was not mined after $hits hits")
                val pieces = level.greatChainNative.chains.values.filter { it.chainId.value !in known }
                val after = pieces.sumOf { it.savedCount - 1 }
                if (after != links - 1) gameTestFail("pieces hold $after links, expected ${links - 1} ($links before)")
                val drops = chainItems(level, spanBox(helper))
                if (drops != wantDrops) gameTestFail("$mode mining dropped $drops Great Chains, expected $wantDrops")
            } finally {
                miner.leave()
            }
        }
    }

    private class PullTear(private val helper: GameTestHelper, private val chains: Int) {
        private val level = helper.level
        private val worldAnchors = ArrayList<BlockPos>()
        private val shipCells = HashSet<BlockPos>()
        private lateinit var ship: ServerShip
        private lateinit var watcher: TestPlayer
        private val shipAnchors = ArrayList<BlockPos>()
        private val ids = ArrayList<Long>()
        private val meters = ArrayList<ChainMeter>()
        private var linksBefore = 0
        private lateinit var known: Set<Long>
        private var pieces: List<NativeGreatChain> = emptyList()
        private var drops = 0

        fun run() {
            TestPlayer.removeLeftovers(level.server)
            for (i in 0 until chains) {
                val z = FIRST_Z + i * Z_STEP
                worldAnchors.add(wallAnchor(helper, BlockPos(PULL_WEST_X, PULL_Y, z), Direction.EAST))
                val anchor = wallAnchor(helper, BlockPos(PULL_WEST_X + PULL_SPAN, PULL_Y, z), Direction.WEST)
                shipCells.add(anchor)
                shipCells.add(anchor.east())
            }
            // One hull: VS2 splits a ship whose pieces do not touch, and the test is about tearing.
            val lastZ = FIRST_Z + (chains - 1) * Z_STEP
            for (z in FIRST_Z..lastZ) {
                val spine = BlockPos(PULL_WEST_X + PULL_SPAN + 2, PULL_Y, z)
                helper.setBlock(spine, Blocks.STONE)
                shipCells.add(helper.absolutePos(spine))
            }
            ship = ShipAssembler.assembleToShipFull(level, shipCells, 1.0).ship
            // VS2 assembly always ends dynamic; the ship must hold still until the pull.
            ship.isStatic = true
            // VS2 loads ships only near a player; an unloaded ship has no body, so GreatChains.link cannot pin to it.
            watcher = TestPlayer.join(level, Vec3.atCenterOf(helper.absolutePos(BlockPos(PULL_WEST_X + PULL_SPAN / 2, PULL_Y + 4, MID_Z))), "pull", GameType.CREATIVE)
            helper.startSequence()
                .thenWaitUntil { if (!ship.voxelsLoaded()) gameTestFail("ship voxels not loaded") }
                .thenWaitUntil {
                    val loaded = level.shipObjectWorld.loadedShips.getById(ship.id) ?: gameTestFail("the ship is not loaded")
                    if (loaded.bodyId == null) gameTestFail("the loaded ship has no physics body yet")
                }
                .thenExecute(::link)
                .thenWaitUntil { if (ids.any { !active(level, it) }) gameTestFail("a chain never became active") }
                .thenIdle(SETTLE_TICKS)
                .thenExecute(::pull)
                .thenWaitUntil {
                    for (m in meters) m.sample()
                    if (ids.any { GreatChainNative.hasRecord(level, it) }) gameTestFail("not cut: ${uncut()}")
                }
                .thenExecute { for (m in meters) m.log() }
                .thenExecute(::checkCut)
                // A torn link or pin that lived on in a piece would tear again here.
                .thenIdle(AFTER_TICKS)
                .thenExecute {
                    if (newRecords().map { it.chainId.value }.toSet() != pieces.map { it.chainId.value }.toSet()) {
                        gameTestFail("a piece tore again after the cut")
                    }
                    if (chainItems(level, pullBox()) != drops) gameTestFail("more links dropped after the cut")
                    stopPull()
                    watcher.leave()
                }
                .thenSucceed()
        }

        private fun link() {
            val box = ship.shipAABB ?: gameTestFail("the ship has no block box")
            val anchor = EKBlocks.GREAT_CHAIN_ANCHOR.get()
            // shipAABB max is exclusive.
            for (x in box.minX() until box.maxX()) for (y in box.minY() until box.maxY()) for (z in box.minZ() until box.maxZ()) {
                val pos = BlockPos(x, y, z)
                if (level.getBlockState(pos).`is`(anchor)) shipAnchors.add(pos)
            }
            if (shipAnchors.size != chains) gameTestFail("found ${shipAnchors.size} ship anchors, expected $chains")
            shipAnchors.sortBy { it.z }
            for (i in 0 until chains) {
                linkOrFail(level, worldAnchors[i], shipAnchors[i])
                val (id, links) = GreatChainNative.chainBetween(level, worldAnchors[i], shipAnchors[i]) ?: gameTestFail("no record for chain $i")
                ids.add(id)
                meters.add(ChainMeter(level, id, "pull $i"))
                linksBefore += links
            }
        }

        /**
         * Pulls the free ship away with a steady world force on the physics thread, as a thruster or a drifting ship
         * pulls: the chains go taut and tear at VS's break force. A teleport is no pull: VS frees Body pins on a
         * teleport. The force stops by itself after [PULL_PHYS_TICKS], so a failed test leaves no flying ship.
         */
        private fun pull() {
            known = level.greatChainNative.chains.keys.toSet()
            val loaded = level.shipObjectWorld.loadedShips.getById(ship.id) ?: gameTestFail("the ship is not loaded")
            loaded.isStatic = false
            val shipId = ship.id
            val dimension = level.dimensionId
            pushes = 0
            listener = vsApi.physTickEvent.on { event, _ -> push(event.world, shipId, dimension) }
        }

        @Volatile private var pushes = 0
        private var listener: RegisteredListener? = null

        // Physics thread.
        @OptIn(PhysTickOnly::class)
        private fun push(physLevel: PhysLevel, shipId: Long, dimension: String) {
            if (physLevel.dimension != dimension || pushes >= PULL_PHYS_TICKS) return
            val ship = physLevel.getShipById(shipId) ?: return
            pushes++
            // VS2 keeps the vectors it is given, so each call gets fresh ones.
            ship.applyWorldForceToModelPos(Vector3d(PULL_FORCE_PER_CHAIN * chains, 0.0, 0.0), Vector3d(ship.transform.positionInShip))
        }

        private fun stopPull() {
            listener?.unregister()
            listener = null
        }

        private fun checkCut() {
            stopPull()
            pieces = newRecords()
            drops = chainItems(level, pullBox())
            val linksAfter = pieces.sumOf { it.savedCount - 1 }
            if (drops != linksBefore - linksAfter) {
                gameTestFail("$drops links dropped, but ${linksBefore - linksAfter} links went ($linksBefore before, $linksAfter in ${pieces.size} pieces)")
            }
            val shipSet = shipAnchors.toSet()
            for (p in pieces) {
                val ends = listOfNotNull(p.anchorA?.pos, p.anchorB?.pos)
                if (ends.any { it in worldAnchors } && ends.any { it in shipSet }) gameTestFail("piece ${p.chainId.value} still joins both sides")
            }
        }

        /** What VS reports for each chain still whole, to tell "VS did not tear it" from "the mod did not cut it". */
        private fun uncut(): String = ids.filter { GreatChainNative.hasRecord(level, it) }.joinToString("; ") { id ->
            val s = GreatChainNative.liveChain(level, id)?.status ?: return@joinToString "$id: no live VS chain"
            val rec = level.greatChainNative.chains[id]
            "$id: ${s.lifecycle} snapped=${s.hasSnapped} broken=${s.brokenLinks} pins=${s.startAttachment}/${s.endAttachment} " +
                "nodes=${s.nodeCount} rest=%.2f anchors=${rec?.anchorA?.pos}/${rec?.anchorB?.pos}".format(s.currentRestLength)
        }

        private fun newRecords(): List<NativeGreatChain> = level.greatChainNative.chains.values.filter { it.chainId.value !in known }

        private fun pullBox() = spanBox(helper).expandTowards(PULL_DISTANCE + PULL_MARGIN, 0.0, 0.0).inflate(PULL_MARGIN)
    }

    private companion object {
        const val SPAN_HOLD_TICKS = 5 * 60 * 20
        const val SETTLE_TIMEOUT = 600
        const val SPAN_BLOCKS = 40
        const val SPAN_WEST_X = 3
        const val SPAN_Y = 18
        const val MID_Z = 6

        const val PULL_WEST_X = 3
        const val PULL_SPAN = 10
        const val PULL_Y = 12
        const val FIRST_Z = 1
        const val Z_STEP = 2
        const val MULTI_CHAINS = 5
        const val SETTLE_TICKS = 40
        const val AFTER_TICKS = 100
        const val PULL_DISTANCE = 30.0

        /** N. Above the 30 MN break force of one chain, with margin over the ship's own inertia. */
        const val PULL_FORCE_PER_CHAIN = 4.0e7

        /** Physics ticks of pull; VS runs several each game tick. */
        const val PULL_PHYS_TICKS = 180
        const val PULL_MARGIN = 8.0
        const val PULL_TIMEOUT = 900
        const val MINE_TIMEOUT = 900

        /** A player's standing eye height. */
        const val EYE_HEIGHT = 1.62

        /** Survival break time of an ancrite chain with a netherite pickaxe is far below this. */
        const val MAX_HITS = 400
    }
}

/** A wall anchor at test cell [cell] whose staple points [out], on a stone block behind it. Returns the world pos. */
internal fun wallAnchor(helper: GameTestHelper, cell: BlockPos, out: Direction): BlockPos {
    helper.setBlock(cell.relative(out.opposite), Blocks.STONE)
    helper.setBlock(cell, anchorState(out))
    return helper.absolutePos(cell)
}

private fun anchorState(out: Direction): BlockState = EKBlocks.GREAT_CHAIN_ANCHOR.get().defaultBlockState()
    .setValue(BlockStateProperties.ATTACH_FACE, AttachFace.WALL)
    .setValue(BlockStateProperties.HORIZONTAL_FACING, out)

/** The player's link path, with stock that always pays. */
internal fun linkOrFail(level: ServerLevel, a: BlockPos, b: BlockPos, slack: Double = 1.0) {
    val outcome = GreatChains.link(level, a, b, Int.MAX_VALUE, slack)
    outcome.failure?.let { gameTestFail("link $a to $b refused: $it") }
}

internal fun active(level: ServerLevel, id: Long): Boolean =
    GreatChainNative.liveChain(level, id)?.status?.lifecycle == ChainLifecycle.ACTIVE

/** Why record [id] counts as torn, or null while it is whole. */
internal fun tearOf(level: ServerLevel, id: Long): String? {
    if (!GreatChainNative.hasRecord(level, id)) return "the record was replaced"
    val status = GreatChainNative.liveChain(level, id)?.status ?: return null
    return if (status.hasSnapped) "VS reports a snap (links ${status.brokenLinks})" else null
}
