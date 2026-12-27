package org.shipwrights.enderkinesis.gametest

import net.minecraft.core.BlockPos
import net.minecraft.gametest.framework.GameTest
import net.minecraft.gametest.framework.GameTestHelper
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.levelgen.structure.BoundingBox
import org.joml.primitives.AABBic
import org.shipwrights.enderkinesis.spell.GasField
import org.shipwrights.enderkinesis.spell.GasJets
import org.shipwrights.enderkinesis.spell.GasKind
import org.shipwrights.enderkinesis.spell.voxelsLoaded
import org.valkyrienskies.core.api.ships.ServerShip
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.assembly.ShipAssembler
import kotlin.math.abs
import kotlin.math.floor

private const val BAY = "enderkinesis_gametest:kelvin_bay"

/** Gas that crosses a ship frame keeps its world mass: a ship cell of scale s holds s³ of world gas. */
class GasFrameGameTest {

    /** Gas in the shipyard air beside a half-scale hull joins the world air (releaseOutside) with the same world mass. */
    @GameTest(template = BAY, timeoutTicks = 400)
    fun scaledHullLeakKeepsWorldMass(helper: GameTestHelper) =
        HullLeak(helper, BlockPos(5, 3, 5), HALF_SCALE).run { box -> BlockPos(box.minX(), box.maxY() + 1, box.minZ()) }

    /**
     * A hull against the room's glass wall: gas in the shipyard air two cells past the wall side has its world point
     * behind the wall. It must stay on the room side of the wall, both as spread ship air and as a vent's intake return
     * (forceDeposit, the path of a vent on the outside of a hull).
     */
    @GameTest(template = BAY, timeoutTicks = 400)
    fun hullAgainstWallLeaksNoGasBehindIt(helper: GameTestHelper) =
        HullLeak(helper, BlockPos(1, 3, 5), 1.0).run(ventPath = true) { box -> BlockPos(box.minX() - 2, box.minY(), box.minZ()) }
}

/** One static one-block ship of [scale] at [hull] in a sealed glass room, with gas put into its shipyard air. */
private class HullLeak(private val helper: GameTestHelper, private val hull: BlockPos, private val scale: Double) {
    private val level = helper.level
    private val room = BoundingBox.fromCorners(helper.absolutePos(BlockPos(1, 2, 1)), helper.absolutePos(BlockPos(EDGE - 1, TOP - 1, EDGE - 1)))
    private val cube = scale * scale * scale
    private lateinit var ship: ServerShip
    private val parts = DoubleArray(PARTS)

    /** [outside] picks the shipyard cell outside the hull box that gets the gas; [ventPath] also force-deposits gas there. */
    @OptIn(GameTickOnly::class)
    fun run(ventPath: Boolean = false, outside: (AABBic) -> BlockPos) {
        for (x in 0..EDGE) for (y in 1..TOP) for (z in 0..EDGE) {
            val wall = x == 0 || x == EDGE || z == 0 || z == EDGE || y == 1 || y == TOP
            helper.setBlock(BlockPos(x, y, z), if (wall) Blocks.GLASS else Blocks.AIR)
        }
        helper.setBlock(hull, Blocks.STONE)
        ship = ShipAssembler.assembleToShipFull(level, setOf(helper.absolutePos(hull)), scale).ship
        // VS2 assembly always ends dynamic; a falling ship carries gas out of the counted room.
        ship.isStatic = true
        var start = 0.0
        helper.startSequence()
            .thenWaitUntil { if (!ship.voxelsLoaded()) gameTestFail("ship voxels not loaded") }
            .thenExecute {
                val box = ship.shipAABB ?: gameTestFail("the ship has no block box")
                val cell = outside(box)
                var taken = GasField.add(level, cell, 1f, KIND)
                if (taken <= 0f) gameTestFail("the shipyard air took no gas")
                if (ventPath) {
                    taken += FORCED - GasField.forceDeposit(level, cell.above(), FORCED, KIND)
                }
                start = worldMass()
                if (parts[NEAR] > BEHIND_WALL_MAX) gameTestFail("the vent path put gas behind the wall ${detail()}")
                if (abs(taken * cube - start) > TOLERANCE) gameTestFail("start: expected ${taken * cube}, got $start ${detail()}")
            }
            .thenIdle(LEAK_TICKS)
            .thenExecute {
                val now = worldMass()
                if (abs(start - now) > TOLERANCE) gameTestFail("world mass after the leak: expected $start, got $now ${detail()}")
                if (parts[NEAR] + parts[NEAR_PARCELS] > BEHIND_WALL_MAX) gameTestFail("gas is outside the room's walls ${detail()}")
            }
            .thenSucceed()
    }

    private fun detail(): String =
        "[room ${parts[ROOM]} ship cells ${parts[SHIP_CELLS]} ship parcels ${parts[SHIP_PARCELS]} | outside the walls: " +
            "cells ${parts[NEAR]}, world parcels ${parts[NEAR_PARCELS]} | ship at ${ship.transform.positionInWorld} static ${ship.isStatic}]"

    /** World mass in world cell units; [parts] gets each share. Gas outside the walls is not in the sum. */
    private fun worldMass(): Double {
        parts.fill(0.0)
        val box = ship.shipAABB
        GasField.forEachLive(level) { k, chunk, cells, _ ->
            if (k != KIND) return@forEachLive
            val it = cells.int2FloatEntrySet().fastIterator()
            while (it.hasNext()) {
                val e = it.next()
                val x = GasField.cellX(ChunkPos.getX(chunk), e.intKey)
                val y = GasField.cellY(level.minBuildHeight, e.intKey)
                val z = GasField.cellZ(ChunkPos.getZ(chunk), e.intKey)
                when {
                    room.isInside(x, y, z) -> parts[ROOM] += e.floatValue
                    box != null && abs(x - box.minX()) < MARGIN && abs(y - box.minY()) < MARGIN && abs(z - box.minZ()) < MARGIN ->
                        parts[SHIP_CELLS] += e.floatValue
                    nearRoom(x, y, z) -> parts[NEAR] += e.floatValue
                }
            }
        }
        GasJets.forEachParcel(level, KIND) { frame, x, y, z, _, held ->
            val bx = floor(x).toInt(); val by = floor(y).toInt(); val bz = floor(z).toInt()
            when {
                frame == ship.id -> parts[SHIP_PARCELS] += held
                frame == 0L && room.isInside(bx, by, bz) -> parts[ROOM] += held
                frame == 0L && nearRoom(bx, by, bz) -> parts[NEAR_PARCELS] += held
            }
        }
        return parts[ROOM] + (parts[SHIP_CELLS] + parts[SHIP_PARCELS]) * cube
    }

    /** Within [AROUND] blocks outside the room: the walls and the air behind them. */
    private fun nearRoom(x: Int, y: Int, z: Int): Boolean =
        x in room.minX() - AROUND..room.maxX() + AROUND && y in room.minY() - AROUND..room.maxY() + AROUND &&
            z in room.minZ() - AROUND..room.maxZ() + AROUND && !room.isInside(x, y, z)

    private companion object {
        val KIND = GasKind.MIASMA
        const val EDGE = 11
        const val TOP = 9
        const val LEAK_TICKS = 40
        const val MARGIN = 6
        const val TOLERANCE = 1e-4
        const val BEHIND_WALL_MAX = 1e-7
        const val FORCED = 0.5f
        const val AROUND = 3
        const val PARTS = 5
        const val ROOM = 0
        const val SHIP_CELLS = 1
        const val SHIP_PARCELS = 2
        const val NEAR = 3
        const val NEAR_PARCELS = 4
    }
}

private const val HALF_SCALE = 0.5
