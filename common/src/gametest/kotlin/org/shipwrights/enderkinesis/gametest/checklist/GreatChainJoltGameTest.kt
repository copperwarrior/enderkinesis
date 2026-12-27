// TEMPORARY checklist GameTests: delete when the set is signed off
@file:OptIn(GameTickOnly::class, VsBeta::class)

package org.shipwrights.enderkinesis.gametest.checklist

import com.mojang.logging.LogUtils
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.gametest.framework.GameTest
import net.minecraft.gametest.framework.GameTestHelper
import net.minecraft.world.level.GameType
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.phys.Vec3
import org.joml.Vector3d
import org.shipwrights.enderkinesis.body.GreatChainNative
import org.shipwrights.enderkinesis.body.GreatChains
import org.shipwrights.enderkinesis.gametest.gameTestFail
import org.shipwrights.enderkinesis.physics.ConcretionLift
import org.shipwrights.enderkinesis.registry.EKBlocks
import org.shipwrights.enderkinesis.spell.voxelsLoaded
import org.shipwrights.enderkinesis.util.gravity
import org.shipwrights.enderkinesis.worldgen.fragment.FRAGMENT_CHAIN_SLACK
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.event.RegisteredListener
import org.valkyrienskies.core.api.ships.ServerShip
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.core.api.util.PhysTickOnly
import org.valkyrienskies.core.api.world.PhysLevel
import org.valkyrienskies.mod.api.vsApi
import org.valkyrienskies.mod.common.assembly.ShipAssembler
import org.valkyrienskies.mod.common.dimensionId
import org.valkyrienskies.mod.common.shipObjectWorld

/**
 * Two hulls of village mass (a temple island of about 26 000 t and a house island of about 11 000 t) on one hanging
 * chain. The test holds them against gravity with the drag of ConcretionLift, then pushes one at 1.5 m/s².
 */
class GreatChainJoltGameTest {

    @GameTest(template = SPAN, batch = "ck40_jolt", timeoutTicks = TIMEOUT)
    fun heavyShipsHoldAOneSecondJolt(helper: GameTestHelper) = Jolt(helper, JOLT_SECONDS).run()

    @GameTest(template = SPAN, batch = "ck40_jolt_long", timeoutTicks = TIMEOUT)
    fun heavyShipsHoldAThreeSecondJolt(helper: GameTestHelper) = Jolt(helper, LONG_JOLT_SECONDS).run()

    private class Jolt(private val helper: GameTestHelper, private val seconds: Int) {
        private val level = helper.level
        private val area = ForcedArea(level, helper.absolutePos(BlockPos(GAP / 2, HEIGHT, MID_Z)), AREA_CHUNKS)
        private lateinit var watcher: TestPlayer
        private lateinit var heavy: ServerShip
        private lateinit var light: ServerShip
        private lateinit var meter: ChainMeter
        private var chainId = 0L
        private var joltedAt = 0L

        // Written on the server thread, read on the physics thread.
        @Volatile private var pushTicks = 0
        private var listener: RegisteredListener? = null

        fun run() {
            TestPlayer.removeLeftovers(level.server)
            helper.startSequence()
                .thenWaitUntil { if (!area.ticking()) gameTestFail("chunks not ticking") }
                .thenExecute(::build)
                .thenWaitUntil { if (!ready(heavy) || !ready(light)) gameTestFail("a ship is not loaded") }
                .thenExecute(::link)
                .thenWaitUntil { if (!active(level, chainId)) gameTestFail("the chain never became active") }
                .thenExecute(::release)
                .thenIdle(SETTLE_TICKS)
                .thenExecute {
                    joltedAt = level.gameTime
                    pushTicks = seconds * PHYS_TICKS_PER_SECOND
                }
                .thenWaitUntil {
                    meter.sample()
                    if (meter.torn == null && level.gameTime - joltedAt < WATCH_TICKS) gameTestFail("watching")
                }
                .thenExecute(::finish)
                .thenSucceed()
        }

        private fun build() {
            val west = hull(BlockPos(-HEAVY_SIDE, HEIGHT, MID_Z), HEAVY_SIDE, BlockPos(0, HEIGHT, MID_Z), Direction.EAST)
            val east = hull(BlockPos(GAP + 1, HEIGHT, MID_Z), LIGHT_SIDE, BlockPos(GAP, HEIGHT, MID_Z), Direction.WEST)
            heavy = ShipAssembler.assembleToShipFull(level, west, 1.0).ship
            light = ShipAssembler.assembleToShipFull(level, east, 1.0).ship
            // VS2 assembly always ends dynamic; both hold still until the chain hangs.
            heavy.isStatic = true
            light.isStatic = true
            watcher = TestPlayer.join(level, Vec3.atCenterOf(helper.absolutePos(BlockPos(GAP / 2, HEIGHT + WATCHER_RISE, MID_Z))), "jolt", GameType.CREATIVE)
        }

        /** An iron cube of [side] from [low] in X, centred on low's Y and Z, with an anchor at [anchor] that points [out]. */
        private fun hull(low: BlockPos, side: Int, anchor: BlockPos, out: Direction): Set<BlockPos> {
            val cells = HashSet<BlockPos>()
            val half = side / 2
            for (x in 0 until side) for (y in -half..half) for (z in -half..half) {
                val cell = low.offset(x, y, z)
                helper.setBlock(cell, Blocks.IRON_BLOCK)
                cells.add(helper.absolutePos(cell))
            }
            cells.add(wallAnchor(helper, anchor, out))
            return cells
        }

        private fun ready(ship: ServerShip): Boolean =
            ship.voxelsLoaded() && level.shipObjectWorld.loadedShips.getById(ship.id)?.bodyId != null

        private fun anchorOf(ship: ServerShip): BlockPos {
            val box = ship.shipAABB ?: gameTestFail("a ship has no block box")
            val anchor = EKBlocks.GREAT_CHAIN_ANCHOR.get()
            // shipAABB max is exclusive.
            for (x in box.minX() until box.maxX()) for (y in box.minY() until box.maxY()) for (z in box.minZ() until box.maxZ()) {
                val pos = BlockPos(x, y, z)
                if (level.getBlockState(pos).`is`(anchor)) return pos
            }
            gameTestFail("a ship lost its anchor")
        }

        private fun link() {
            val a = anchorOf(heavy)
            val b = anchorOf(light)
            GreatChains.link(level, a, b, Int.MAX_VALUE, FRAGMENT_CHAIN_SLACK, hang = true).failure?.let { gameTestFail("link refused: $it") }
            chainId = GreatChainNative.chainBetween(level, a, b)?.first ?: gameTestFail("no chain record")
            meter = ChainMeter(level, chainId, "jolt ${seconds}s", REST_AFTER)
            LOG.info("[chain meter] jolt {}s: ship masses {} and {} kg", seconds, heavy.inertiaData.mass, light.inertiaData.mass)
        }

        private fun release() {
            val heavyId = heavy.id
            val lightId = light.id
            val dimension = level.dimensionId
            listener = vsApi.physTickEvent.on { event, _ -> hold(event.world, dimension, heavyId, lightId) }
            for (id in longArrayOf(heavyId, lightId)) level.shipObjectWorld.loadedShips.getById(id)?.isStatic = false
        }

        // Physics thread.
        @OptIn(PhysTickOnly::class)
        private fun hold(physLevel: PhysLevel, dimension: String, heavyId: Long, lightId: Long) {
            if (physLevel.dimension != dimension) return
            val gravity = physLevel.gravity()
            val push = pushTicks
            for (id in longArrayOf(heavyId, lightId)) {
                val ship = physLevel.getShipById(id) ?: continue
                if (ship.isStatic) continue
                val jolt = if (id == lightId && push > 0) JOLT * ship.mass else 0.0
                // VS2 keeps the vector it is given, so each call gets a fresh one.
                ship.applyWorldForceToBodyPos(
                    Vector3d(ship.velocity).mul(-ConcretionLift.LINEAR_DRAG * ship.mass).add(jolt, ship.mass * gravity, 0.0),
                )
            }
            if (push > 0) pushTicks = push - 1
        }

        private fun finish() {
            meter.log()
            for (ship in listOf(heavy, light)) level.shipObjectWorld.loadedShips.getById(ship.id)?.isStatic = true
            listener?.unregister()
            listener = null
            for (ship in listOf(heavy, light)) {
                val live = level.shipObjectWorld.loadedShips.getById(ship.id) ?: continue
                ShipAssembler.deleteShip(level, live, false, false)
            }
            watcher.leave()
            area.release()
            meter.torn?.let { gameTestFail("the chain tore: $it") }
        }
    }

    private companion object {
        val LOG = LogUtils.getLogger()

        /** m/s². */
        const val JOLT = 1.5
        const val JOLT_SECONDS = 1
        const val LONG_JOLT_SECONDS = 3
        const val PHYS_TICKS_PER_SECOND = 60

        /** Iron cubes: 15³ and 11³ blocks at 7850 kg. */
        const val HEAVY_SIDE = 15
        const val LIGHT_SIDE = 11
        const val GAP = 16
        const val HEIGHT = 60
        const val MID_Z = 6
        const val WATCHER_RISE = 14
        const val AREA_CHUNKS = 3
        const val SETTLE_TICKS = 60
        const val WATCH_TICKS = 700L
        const val REST_AFTER = 640
        const val TIMEOUT = 2400
    }
}
