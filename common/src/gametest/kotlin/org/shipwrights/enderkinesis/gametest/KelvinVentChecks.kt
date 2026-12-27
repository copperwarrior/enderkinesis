package org.shipwrights.enderkinesis.gametest

import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.gametest.framework.GameTestHelper
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.properties.BlockStateProperties
import net.minecraft.world.level.levelgen.structure.BoundingBox
import org.joml.primitives.AABBic
import org.shipwrights.enderkinesis.compat.kelvin.KelvinGases
import org.shipwrights.enderkinesis.compat.kelvin.KelvinGasVentBlockEntity
import org.shipwrights.enderkinesis.compat.kelvin.KelvinVentNode
import org.shipwrights.enderkinesis.compat.kelvin.ONE_ATMOSPHERE_PA
import org.shipwrights.enderkinesis.compat.kelvin.amountToKg
import org.shipwrights.enderkinesis.compat.kelvin.kgToAmount
import org.shipwrights.enderkinesis.registry.EKBlocks
import org.shipwrights.enderkinesis.spell.GasField
import org.shipwrights.enderkinesis.spell.GasJets
import org.shipwrights.enderkinesis.spell.GasKind
import org.shipwrights.enderkinesis.spell.voxelsLoaded
import org.shipwrights.enderkinesis.worldgen.ShipCrew
import org.valkyrienskies.core.api.ships.ServerShip
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.kelvin.KelvinMod
import org.valkyrienskies.kelvin.api.ConnectionType
import org.valkyrienskies.kelvin.api.DuctNetwork
import org.valkyrienskies.kelvin.api.DuctNodePos
import org.valkyrienskies.kelvin.api.edges.PipeDuctEdge
import org.valkyrienskies.kelvin.api.nodes.PipeDuctNode
import org.valkyrienskies.kelvin.impl.registry.GasTypeRegistry
import org.valkyrienskies.kelvin.util.KelvinExtensions.toDuctNodePos
import org.valkyrienskies.mod.common.assembly.ShipAssembler
import kotlin.math.abs
import kotlin.math.floor

/**
 * The bay is a sealed glass room, so each test counts only its own gas. The vent sits at [VENT] facing east; the stand-in
 * duct is a bare Kelvin node in a stone block behind or ahead of it.
 */
internal class KelvinVentChecks(private val helper: GameTestHelper) {
    private val level: ServerLevel = helper.level
    private val kelvin: DuctNetwork<ServerLevel> = KelvinMod.getKelvin()
    private val vent = helper.absolutePos(VENT)
    private val back = helper.absolutePos(VENT.west())
    private val front = helper.absolutePos(VENT.east())
    private val input = back
    private val room: BoundingBox = BoundingBox.fromCorners(helper.absolutePos(ROOM_MIN), helper.absolutePos(ROOM_MAX))

    fun ductToField(ticks: Int) {
        buildRoom()
        placeVent(powered = true)
        val duct = duct(back)
        putKg(duct, GasKind.MIASMA, GasKind.MIASMA.amountToKg(1.0, 1.0))
        val start = total(GasKind.MIASMA, duct)
        helper.startSequence()
            .thenIdle(ticks)
            .thenExecute {
                expectClose("Miasma total", start, total(GasKind.MIASMA, duct), breakdown(GasKind.MIASMA, duct))
                val out = fieldIn(GasKind.MIASMA) + parcelsIn(GasKind.MIASMA)
                if (out < MOVED_MIN) gameTestFail("the vent sent only $out Miasma out of the duct")
                removeNode(duct)
            }
            .thenSucceed()
    }

    fun fieldToDuct(ticks: Int) {
        buildRoom()
        placeVent(powered = true)
        val duct = duct(front)
        val added = GasField.add(level, input, 1f, GasKind.MIASMA).toDouble()
        expectClose("field fill", 1.0, added)
        val start = total(GasKind.MIASMA, duct)
        helper.startSequence()
            .thenIdle(ticks)
            .thenExecute {
                expectClose("Miasma total", start, total(GasKind.MIASMA, duct), breakdown(GasKind.MIASMA, duct))
                val inDucts = amount(ventNode(), GasKind.MIASMA) + amount(duct, GasKind.MIASMA)
                if (inDucts < MOVED_MIN) gameTestFail("the vent put only $inDucts Miasma into the duct")
                removeNode(duct)
            }
            .thenSucceed()
    }

    fun fullNetwork(ticks: Int) {
        buildRoom()
        placeVent(powered = true)
        val duct = duct(front)
        putKg(ventNode(), GasKind.MIASMA, GasKind.MIASMA.amountToKg(GasField.MAX_AMOUNT.toDouble(), 1.0))
        putKg(duct, GasKind.MIASMA, GasKind.MIASMA.amountToKg(GasField.MAX_AMOUNT.toDouble(), 1.0))
        val field = GasField.add(level, input, FULL_FIELD, GasKind.MIASMA).toDouble()
        val start = total(GasKind.MIASMA, duct)
        helper.startSequence()
            .thenIdle(ticks)
            .thenExecute {
                expectClose("Miasma total", start, total(GasKind.MIASMA, duct), breakdown(GasKind.MIASMA, duct))
                expectClose("field left alone", field, fieldIn(GasKind.MIASMA) + parcelsIn(GasKind.MIASMA))
                if (kelvin.getNodeAt(ventNode()) == null) gameTestFail("the vent node is gone")
                val atm = kelvin.getPressureAt(ventNode()) / ONE_ATMOSPHERE_PA
                if (atm > GasField.MAX_AMOUNT + PRESSURE_SLACK_ATM) gameTestFail("the vent node holds $atm atm")
                removeNode(duct)
            }
            .thenSucceed()
    }

    fun foreignGas(ticks: Int) {
        buildRoom()
        placeVent(powered = true)
        val duct = duct(back)
        val air = GasTypeRegistry.getGasType(ResourceLocation(KelvinMod.MOD_ID, "air")) ?: gameTestFail("Kelvin has no air gas")
        check(kelvin.addGasAtTemperature(duct, air, AIR_KG, ROOM_K)) { "Kelvin refused the test air" }
        putKg(duct, GasKind.MIASMA, GasKind.MIASMA.amountToKg(HALF, 1.0))
        val start = total(GasKind.MIASMA, duct)
        helper.startSequence()
            .thenIdle(ticks)
            .thenExecute {
                expectClose("Miasma total", start, total(GasKind.MIASMA, duct), breakdown(GasKind.MIASMA, duct))
                val left = (kelvin.getGasMassAt(ventNode())[air] ?: 0.0) + (kelvin.getGasMassAt(duct)[air] ?: 0.0)
                if (left > AIR_KG * HALF) gameTestFail("$left kg of $AIR_KG kg air is still in the ducts")
                removeNode(duct)
            }
            .thenSucceed()
    }

    fun reload() {
        buildRoom()
        placeVent(powered = false)
        val node = ventNode()
        putKg(node, GasKind.MIASMA, GasKind.MIASMA.amountToKg(1.0, 1.0))
        val be = ventEntity()
        val saved = be.saveWithoutMetadata()
        // The chunk is away and Kelvin moves gas out of the live node.
        check(kelvin.removeGas(node, KelvinGases.of(GasKind.MIASMA), GasKind.MIASMA.amountToKg(RELOAD_TAKEN, 1.0))) { "Kelvin refused the removal" }
        be.load(saved)
        expectClose("live node after a chunk reload", 1.0 - RELOAD_TAKEN, amount(node, GasKind.MIASMA))
        // A server restart: Kelvin starts without the node, and the save puts it back.
        kelvin.removeNode(node)
        be.load(saved)
        if (kelvin.getNodeAt(node) !is KelvinVentNode) gameTestFail("the save did not bring the vent node back")
        expectClose("node after a restart", 1.0, amount(node, GasKind.MIASMA))
        helper.succeed()
    }

    @OptIn(GameTickOnly::class)
    fun scaledShip(ticks: Int) {
        buildRoom()
        placeVent(powered = true)
        helper.setBlock(VENT.west(), Blocks.STONE)
        val kind = GasKind.MIASMA
        putKg(ventNode(), kind, kind.amountToKg(HALF, 1.0))
        val kg = kelvin.getGasMassAt(ventNode())[KelvinGases.of(kind)] ?: 0.0
        val blocks = setOf(vent, back, helper.absolutePos(POWER))
        val assembled = ShipAssembler.assembleToShipFull(level, blocks, SHIP_SCALE)
        val ship = assembled.ship
        // VS2 assembly always ends dynamic; a falling, recoiling ship carries gas out of the counted room.
        ship.isStatic = true
        val offset = ShipCrew.assemblyOffset(blocks, assembled.toCenter)
        val shipVent = vent.offset(offset)
        val shipBack = back.offset(offset)
        val shipNode = shipVent.toDuctNodePos(level.dimension().location())
        if (kelvin.getNodeAt(ventNode()) != null) gameTestFail("the world node stayed after assembly")
        expectClose("node gas carried onto the ship", kg, kelvin.getGasMassAt(shipNode)[KelvinGases.of(kind)] ?: 0.0)
        lateinit var duct: DuctNodePos
        var start = 0.0
        helper.startSequence()
            .thenWaitUntil { if (!ship.voxelsLoaded()) gameTestFail("ship voxels not loaded") }
            .thenExecute {
                duct = duct(shipBack, shipNode)
                start = shipTotal(kind, ship, shipNode, duct, shipVent)
            }
            .thenIdle(ticks)
            .thenExecute {
                expectClose(
                    "Miasma world mass on the scaled ship", start, shipTotal(kind, ship, shipNode, duct, shipVent),
                    shipBreakdown(kind, ship, shipNode, duct, shipVent),
                )
                removeNode(duct)
            }
            .thenSucceed()
    }

    /**
     * Probe for the Hrass Sack report: one sack feed (1.0 cell unit of Drake Breath) into a front-duct vent joined to a
     * 0.4 m³ pipe, the Clockwork duct volume. Logs both nodes each tick, then empties them with removeGas. Hard checks:
     * the nodes hold the fed mass, the pressure stays under 2 atm, and an empty node reads 0 Pa.
     */
    fun sackFeedProbe(ticks: Int) {
        buildRoom()
        placeVent(powered = true)
        val at = front.toDuctNodePos(level.dimension().location())
        kelvin.addNode(at, PipeDuctNode(at, volume = CLOCKWORK_DUCT_VOLUME, maxPressure = PIPE_LIMIT, maxTemperature = PIPE_HEAT_LIMIT, heatCapacity = PIPE_WALL))
        kelvin.addEdge(ventNode(), at, PipeDuctEdge(ConnectionType.PIPE, ventNode(), at))
        level.setBlockAndUpdate(front, Blocks.STONE.defaultBlockState())
        val kind = GasKind.DRAKE_BREATH
        val state = level.getBlockState(vent)
        val block = state.block as org.shipwrights.enderkinesis.block.GasVentBlock
        val room = block.intakeRoom(level, vent, state, kind, SACK_FEED)
        val fed = block.feed(level, vent, state, kind, room)
        val fedKg = kind.amountToKg(fed.toDouble(), 1.0)
        probe("fed room=$room fed=$fed kg=$fedKg", at)
        var tick = 0
        helper.startSequence()
            .thenExecuteFor(ticks) {
                tick++
                probe("t=$tick", at)
                val kg = (kelvin.getGasMassAt(ventNode())[KelvinGases.of(kind)] ?: 0.0) + (kelvin.getGasMassAt(at)[KelvinGases.of(kind)] ?: 0.0)
                if (abs(kg - fedKg) > fedKg * MASS_SLACK) gameTestFail("t=$tick nodes hold $kg kg of the fed $fedKg kg")
                for (n in arrayOf(ventNode(), at)) {
                    val atm = kelvin.getPressureAt(n) / ONE_ATMOSPHERE_PA
                    if (atm > GasField.MAX_AMOUNT + PRESSURE_SLACK_ATM) gameTestFail("t=$tick node $n reads $atm atm")
                }
            }
            .thenExecute {
                for (n in arrayOf(ventNode(), at)) {
                    for (gas in kelvin.getGasMassAt(n).keys.toList()) {
                        check(kelvin.removeGas(n, gas, kelvin.getGasMassAt(n)[gas] ?: 0.0)) { "Kelvin refused the removal at $n" }
                    }
                }
                probe("emptied", at)
                for (n in arrayOf(ventNode(), at)) {
                    val mass = kelvin.getGasMassAt(n).values.sum()
                    if (mass <= EMPTY_KG && kelvin.getPressureAt(n) > EMPTY_PA) gameTestFail("node $n holds $mass kg but reads ${kelvin.getPressureAt(n)} Pa")
                }
                removeNode(at)
            }
            .thenSucceed()
    }

    private fun probe(what: String, duct: DuctNodePos) {
        for ((name, n) in arrayOf("vent" to ventNode(), "duct" to duct)) {
            LOG.info(
                "[EkKelvinProbe] {} {} p={} Pa T={} K E={} J masses={}", what, name, kelvin.getPressureAt(n),
                kelvin.getTemperatureAt(n), kelvin.getHeatEnergy(n), kelvin.getGasMassAt(n).entries.joinToString { "${it.key.name}=${it.value}" },
            )
        }
    }

    fun breakVent() {
        buildRoom()
        placeVent(powered = false)
        val node = ventNode()
        putKg(node, GasKind.MIASMA, GasKind.MIASMA.amountToKg(1.0, 1.0))
        helper.destroyBlock(VENT)
        if (kelvin.getNodeAt(node) != null) gameTestFail("the vent node stayed after the break")
        expectClose("node gas back in the field", 1.0, fieldIn(GasKind.MIASMA) + parcelsIn(GasKind.MIASMA))
        helper.succeed()
    }

    private fun buildRoom() {
        for (x in 0..ROOM_EDGE) for (y in 1..ROOM_TOP) for (z in 0..ROOM_EDGE) {
            val wall = x == 0 || x == ROOM_EDGE || z == 0 || z == ROOM_EDGE || y == 1 || y == ROOM_TOP
            helper.setBlock(BlockPos(x, y, z), if (wall) Blocks.GLASS.defaultBlockState() else Blocks.AIR.defaultBlockState())
        }
    }

    private fun placeVent(powered: Boolean) {
        helper.setBlock(VENT, EKBlocks.GAS_VENT.get().defaultBlockState().setValue(BlockStateProperties.FACING, Direction.EAST))
        if (powered) helper.setBlock(POWER, Blocks.REDSTONE_BLOCK)
        if (kelvin.getNodeAt(ventNode()) !is KelvinVentNode) gameTestFail("the vent placed no Kelvin node")
    }

    private fun ventEntity(): KelvinGasVentBlockEntity =
        level.getBlockEntity(vent) as? KelvinGasVentBlockEntity ?: gameTestFail("the vent has no Kelvin block entity")

    private fun ventNode(): DuctNodePos = vent.toDuctNodePos(level.dimension().location())

    /** A bare pipe node in a stone block at [at], joined to the vent node at [to]. */
    private fun duct(at: BlockPos, to: DuctNodePos = ventNode()): DuctNodePos {
        if (level.getBlockState(at).isAir) level.setBlockAndUpdate(at, Blocks.STONE.defaultBlockState())
        val node = at.toDuctNodePos(level.dimension().location())
        kelvin.addNode(node, PipeDuctNode.DEFAULT(node))
        kelvin.addEdge(to, node, PipeDuctEdge(ConnectionType.PIPE, to, node))
        return node
    }

    private fun removeNode(node: DuctNodePos) = kelvin.removeNode(node)

    private fun putKg(node: DuctNodePos, kind: GasKind, kg: Double) {
        check(kelvin.addGasAtTemperature(node, KelvinGases.of(kind), kg, ROOM_K)) { "Kelvin refused gas at $node" }
    }

    private fun amount(node: DuctNodePos, kind: GasKind, scale: Double = 1.0): Double =
        kind.kgToAmount(kelvin.getGasMassAt(node)[KelvinGases.of(kind)] ?: 0.0, scale)

    /** All gas of [kind] in the room, in world cell units: field, jets, free parcels and both nodes. */
    private fun total(kind: GasKind, duct: DuctNodePos): Double =
        fieldIn(kind) + parcelsIn(kind) + GasJets.budget(level, vent.asLong(), kind) + amount(ventNode(), kind) + amount(duct, kind)

    /** World mass of [kind] in world cell units: ship cells, ship-frame parcels and the ship jet's budget count s³ each. */
    @Suppress("LongParameterList") // The ship, its two nodes and the vent.
    private fun shipTotal(kind: GasKind, ship: ServerShip, node: DuctNodePos, duct: DuctNodePos, shipVent: BlockPos): Double {
        val cube = SHIP_SCALE * SHIP_SCALE * SHIP_SCALE
        val onShip = shipField(kind, ship.shipAABB) + shipParcels(kind, ship.id) + GasJets.budget(level, shipVent.asLong(), kind)
        return fieldIn(kind) + parcelsIn(kind) + onShip * cube + amount(node, kind) + amount(duct, kind)
    }

    private fun fieldIn(kind: GasKind): Double = cellsIn(kind) { x, y, z -> room.isInside(x, y, z) }

    private fun shipField(kind: GasKind, box: AABBic?): Double {
        box ?: return 0.0
        return cellsIn(kind) { x, y, z ->
            x >= box.minX() - SHIP_MARGIN && x < box.maxX() + SHIP_MARGIN && y >= box.minY() - SHIP_MARGIN &&
                y < box.maxY() + SHIP_MARGIN && z >= box.minZ() - SHIP_MARGIN && z < box.maxZ() + SHIP_MARGIN
        }
    }

    private inline fun cellsIn(kind: GasKind, crossinline inside: (Int, Int, Int) -> Boolean): Double {
        var sum = 0.0
        GasField.forEachLive(level) { k, chunk, cells, _ ->
            if (k != kind) return@forEachLive
            val it = cells.int2FloatEntrySet().fastIterator()
            while (it.hasNext()) {
                val e = it.next()
                val x = GasField.cellX(ChunkPos.getX(chunk), e.intKey)
                val y = GasField.cellY(level.minBuildHeight, e.intKey)
                val z = GasField.cellZ(ChunkPos.getZ(chunk), e.intKey)
                if (inside(x, y, z)) sum += e.floatValue
            }
        }
        return sum
    }

    private fun parcelsIn(kind: GasKind): Double {
        var sum = 0.0
        GasJets.forEachParcel(level, kind) { frame, x, y, z, _, held ->
            if (frame == 0L && room.isInside(floor(x).toInt(), floor(y).toInt(), floor(z).toInt())) sum += held
        }
        return sum
    }

    private fun shipParcels(kind: GasKind, ship: Long): Double {
        var sum = 0.0
        GasJets.forEachParcel(level, kind) { frame, _, _, _, _, held -> if (frame == ship) sum += held }
        return sum
    }

    private fun expectClose(what: String, expected: Double, actual: Double, detail: () -> String = { "" }) {
        if (abs(expected - actual) > TOLERANCE) gameTestFail("$what: expected $expected, got $actual ${detail()}")
    }

    /** The parts of [total], and gas that the total does not count: around the room, and in closed cells in the room. */
    private fun breakdown(kind: GasKind, duct: DuctNodePos): () -> String = {
        "[field ${fieldIn(kind)} parcels ${parcelsIn(kind)} budget ${GasJets.budget(level, vent.asLong(), kind)} " +
            "ventNode ${amount(ventNode(), kind)} ductNode ${amount(duct, kind)} | uncounted: ${uncounted(kind)}]"
    }

    @Suppress("LongParameterList") // The ship, its two nodes and the vent.
    private fun shipBreakdown(kind: GasKind, ship: ServerShip, node: DuctNodePos, duct: DuctNodePos, shipVent: BlockPos): () -> String = {
        "[world field ${fieldIn(kind)} world parcels ${parcelsIn(kind)} ship cells ${shipField(kind, ship.shipAABB)} " +
            "ship parcels ${shipParcels(kind, ship.id)} budget ${GasJets.budget(level, shipVent.asLong(), kind)} " +
            "nodes ${amount(node, kind)} + ${amount(duct, kind)} (world units) ship at ${ship.transform.positionInWorld} " +
            "static ${ship.isStatic} | uncounted: ${uncounted(kind)}]"
    }

    /** World cells and world parcels within [AROUND] blocks outside the room, cells in the room that are not open, and free parcels anywhere. */
    private fun uncounted(kind: GasKind): String {
        val near = BoundingBox(room.minX() - AROUND, room.minY() - AROUND, room.minZ() - AROUND, room.maxX() + AROUND, room.maxY() + AROUND, room.maxZ() + AROUND)
        val outside = cellsIn(kind) { x, y, z -> near.isInside(x, y, z) && !room.isInside(x, y, z) }
        val closed = cellsIn(kind) { x, y, z -> room.isInside(x, y, z) && !GasField.open(level, BlockPos(x, y, z)) }
        var nearParcels = 0.0
        GasJets.forEachParcel(level, kind) { frame, x, y, z, _, held ->
            val bx = floor(x).toInt(); val by = floor(y).toInt(); val bz = floor(z).toInt()
            if (frame == 0L && near.isInside(bx, by, bz) && !room.isInside(bx, by, bz)) nearParcels += held
        }
        return "cells near room $outside, parcels near room $nearParcels, closed cells in room $closed"
    }

    private companion object {
        val VENT = BlockPos(5, 2, 5)
        val POWER = BlockPos(5, 2, 6)
        val ROOM_MIN = BlockPos(1, 2, 1)
        val ROOM_MAX = BlockPos(10, 8, 10)
        const val ROOM_EDGE = 11
        const val ROOM_TOP = 9
        const val TOLERANCE = 1e-4
        const val MOVED_MIN = 0.05
        const val FULL_FIELD = 1.5f
        const val PRESSURE_SLACK_ATM = 0.05
        const val AIR_KG = 1.0
        const val HALF = 0.5
        const val RELOAD_TAKEN = 0.4
        const val ROOM_K = 273.15
        const val SHIP_SCALE = 0.5
        const val SHIP_MARGIN = 4
        const val AROUND = 3
        val LOG: org.slf4j.Logger = com.mojang.logging.LogUtils.getLogger()
        const val CLOCKWORK_DUCT_VOLUME = 0.4
        const val PIPE_LIMIT = 16_375_049.0
        const val PIPE_HEAT_LIMIT = 1478.0
        const val PIPE_WALL = 449.0
        const val SACK_FEED = 1.0f
        const val MASS_SLACK = 1e-6
        const val EMPTY_KG = 1e-12
        const val EMPTY_PA = 1e-6
    }
}
