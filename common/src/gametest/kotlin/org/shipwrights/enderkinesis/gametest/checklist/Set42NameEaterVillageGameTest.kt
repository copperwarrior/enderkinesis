// TEMPORARY checklist GameTests: delete when the set is signed off
@file:OptIn(GameTickOnly::class, VsBeta::class)

package org.shipwrights.enderkinesis.gametest.checklist

import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.gametest.framework.GameTest
import net.minecraft.gametest.framework.GameTestHelper
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.GameType
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.block.state.properties.BlockStateProperties
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec3
import org.joml.Vector3d
import org.shipwrights.enderkinesis.body.GreatChainLinkMeasure
import org.shipwrights.enderkinesis.body.GreatChainNative
import org.shipwrights.enderkinesis.body.UnitState
import org.shipwrights.enderkinesis.body.bodyUnits
import org.shipwrights.enderkinesis.body.crepusculights
import org.shipwrights.enderkinesis.entity.NameEaterEntity
import org.shipwrights.enderkinesis.gametest.gameTestFail
import org.shipwrights.enderkinesis.registry.EKBlocks
import org.shipwrights.enderkinesis.registry.EKEntities
import org.shipwrights.enderkinesis.worldgen.fragment.FragmentPair
import org.shipwrights.enderkinesis.worldgen.fragment.NO_HOME
import org.shipwrights.enderkinesis.worldgen.fragment.NameEaterVillageStructure
import org.shipwrights.enderkinesis.worldgen.fragment.SiteKind
import org.shipwrights.enderkinesis.worldgen.fragment.TemplateBlocks
import org.shipwrights.enderkinesis.worldgen.fragment.VillageRecord
import org.shipwrights.enderkinesis.worldgen.fragment.YgannFragmentData
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.shipObjectWorld

/** Set 42: Name Eater village. Each test has its own batch, as all of them use Ygann. */
class Set42NameEaterVillageGameTest {

    /**
     * A village placed by `/place structure` through the real worldgen and fragment builder. Over 2 minutes with the
     * fragments free and held by ConcretionLift, no chain tears and no chained pair moves further apart than its chain
     * allows (the ConcretionRepulsion regression). Then the lamps and the house plots are checked.
     */
    @GameTest(template = PAD, batch = "ck42_village", timeoutTicks = VILLAGE_BUILD_TICKS + VILLAGE_HOLD_TICKS + VILLAGE_MARGIN)
    fun newVillageHoldsItsChains(helper: GameTestHelper) = VillageRun(helper).run()

    @GameTest(template = PAD, batch = "ck42_doorway", timeoutTicks = WALK_TIMEOUT)
    fun passesOneWideThreeTallDoorway(helper: GameTestHelper) = DoorRun(helper, door = null).run()

    @GameTest(template = PAD, batch = "ck42_wood_door", timeoutTicks = WALK_TIMEOUT)
    fun opensAndClosesWoodenDoor(helper: GameTestHelper) = DoorRun(helper, door = Blocks.OAK_DOOR).run()

    @GameTest(template = PAD, batch = "ck42_iron_door", timeoutTicks = WALK_TIMEOUT)
    fun doesNotPathThroughIronDoor(helper: GameTestHelper) = DoorRun(helper, door = Blocks.IRON_DOOR).run()

    private class VillageRun(private val helper: GameTestHelper) {
        private val level = ygann(helper)
        private val centre = BlockPos(VILLAGE_X, VILLAGE_Y, VILLAGE_Z)
        private val data = YgannFragmentData.get(level)
        private val area = ForcedArea(level, centre, VILLAGE_CHUNK_RADIUS)
        private val knownVillages = data.villages.keys.toLongArray().toSet()
        private lateinit var watcher: TestPlayer
        private var record: VillageRecord? = null

        /** House site seed to its ship and home cell, caught while the job exists. */
        private val houses = HashMap<Long, Triple<Long, BlockPos, Int>>()
        private val spans = ArrayList<Span>()
        private val meters = LinkedHashMap<Long, ChainMeter>()
        private val startY = HashMap<Long, Double>()
        private var holdStart = 0L
        private val faults = ArrayList<String>()

        fun run() {
            TestPlayer.removeLeftovers(level.server)
            helper.startSequence()
                .thenWaitUntil { if (!area.ticking()) gameTestFail("Ygann chunks not ticking") }
                .thenExecute {
                    // VS2 loads ships near players; the watcher never ticks, so it never falls.
                    watcher = TestPlayer.join(level, Vec3.atCenterOf(centre.above(WATCHER_RISE)), "watcher", GameType.CREATIVE)
                    val source = level.server.createCommandSourceStack().withLevel(level).withPosition(Vec3.atCenterOf(centre))
                        .withPermission(COMMAND_PERMISSION).withSuppressedOutput()
                    level.server.commands.performPrefixedCommand(
                        source, "place structure enderkinesis:name_eater_village ${centre.x} ${centre.y} ${centre.z}",
                    )
                }
                .thenWaitUntil { if (!built()) gameTestFail("the village is not built: ${progress()}") }
                .thenExecute(::startHold)
                .thenWaitUntil {
                    checkHold()
                    if (faults.isEmpty() && level.gameTime - holdStart < VILLAGE_HOLD_TICKS) gameTestFail("holding")
                }
                .thenExecute {
                    for (m in meters.values) m.log()
                    if (faults.isNotEmpty()) gameTestFail("after ${level.gameTime - holdStart} ticks: ${faults.take(MAX_FAULTS)}")
                    checkLamps()
                    checkPlots()
                    watcher.leave()
                    area.release()
                }
                .thenSucceed()
        }

        private fun villagePairs(id: Long): List<FragmentPair> = data.pairs.filter { it.village == id }

        private fun built(): Boolean {
            val r = record ?: data.villages.values.firstOrNull { it.id !in knownVillages }?.also { record = it } ?: return false
            var jobs = 0
            for (job in data.jobs) {
                if (job.site.village != r.id) continue
                jobs++
                if (job.site.kind == SiteKind.HOUSE && job.homeCell != NO_HOME) houses[job.site.seed] = Triple(job.shipId, BlockPos.of(job.homeCell), job.site.variant)
            }
            val pairs = villagePairs(r.id)
            meterChains(pairs)
            return jobs == 0 && pairs.isNotEmpty() && pairs.all { it.laid }
        }

        /** From the tick a chain is laid, so the release of its ships is measured too. */
        private fun meterChains(pairs: List<FragmentPair>) {
            for (pair in pairs) {
                if (!pair.laid) continue
                val (id, _) = GreatChainNative.chainBetween(level, pair.a.anchor ?: continue, pair.b.anchor ?: continue) ?: continue
                meters.getOrPut(id) { ChainMeter(level, id, "village") }
            }
            for (m in meters.values) m.sample()
        }

        private fun progress(): String {
            val r = record ?: return "no village record yet"
            return "jobs ${data.jobs.count { it.site.village == r.id }}, pairs ${villagePairs(r.id).count { it.laid }}/${villagePairs(r.id).size} laid"
        }

        private fun startHold() {
            val r = checkNotNull(record)
            for (pair in villagePairs(r.id)) {
                val a = pair.a.anchor ?: gameTestFail("a laid pair has no anchor")
                val b = pair.b.anchor ?: gameTestFail("a laid pair has no anchor")
                val (_, links) = GreatChainNative.chainBetween(level, a, b) ?: gameTestFail("no chain for a laid pair $a - $b")
                spans.add(Span(pair, links * GreatChainLinkMeasure.maxPitch))
            }
            val ships = r.ships.values.toLongArray()
            if (ships.isEmpty()) gameTestFail("the village record lists no ships")
            for (id in ships) startY[id] = level.shipObjectWorld.loadedShips.getById(id)?.transform?.positionInWorld?.y()
                ?: gameTestFail("village ship $id is not loaded")
            holdStart = level.gameTime
        }

        private fun checkHold() {
            for (m in meters.values) m.sample()
            if (faults.isNotEmpty()) return
            for (s in spans) {
                val a = checkNotNull(s.pair.a.anchor)
                val b = checkNotNull(s.pair.b.anchor)
                if (GreatChainNative.chainBetween(level, a, b) == null) {
                    faults.add("chain $a - $b tore")
                    continue
                }
                val d = anchorDistance(s.pair) ?: continue
                if (d > s.taut * TAUT_GIVE + HOOK_GIVE) faults.add("pair $a - $b is %.2f apart, chain allows %.2f".format(d, s.taut))
            }
            val units = level.bodyUnits
            for ((id, y0) in startY) {
                val ship = level.shipObjectWorld.loadedShips.getById(id) ?: continue
                val state = units.unitOfShip(id)?.let(units::stateOf)
                // A static ship feels no repulsion, so the check would pass for nothing.
                if (ship.isStatic || state != UnitState.ACTIVE) faults.add("ship $id is not free (static ${ship.isStatic}, unit $state)")
                if (ship.transform.positionInWorld.y() < y0 - MAX_SINK) faults.add("ship $id sank: ConcretionLift does not hold it")
            }
        }

        private fun anchorDistance(pair: FragmentPair): Double? {
            val a = worldOf(pair.a.shipId, checkNotNull(pair.a.anchor)) ?: return null
            val b = worldOf(pair.b.shipId, checkNotNull(pair.b.anchor)) ?: return null
            return a.distance(b)
        }

        private fun worldOf(shipId: Long, cell: BlockPos): Vector3d? {
            val ship = level.shipObjectWorld.loadedShips.getById(shipId) ?: return null
            return ship.transform.shipToWorld.transformPosition(Vector3d(cell.x + HALF, cell.y + HALF, cell.z + HALF))
        }

        private fun checkLamps() {
            val lamps = level.crepusculights.lamps
            for (s in spans) {
                val (id, _) = GreatChainNative.chainBetween(level, checkNotNull(s.pair.a.anchor), checkNotNull(s.pair.b.anchor))
                    ?: gameTestFail("a chain went before the lamp check")
                val hung = lamps.count { lamp -> lamp.minis.any { it.target == id } }
                if (hung != s.pair.lamps) gameTestFail("chain $id carries $hung lamps, the plan says ${s.pair.lamps}")
            }
        }

        /**
         * HouseSeat: the house sits on the fragment surface. Each footprint column is trimmed or raised to the pad row
         * and keeps its own top block there; template grass is never placed; every other template block is.
         */
        private fun checkPlots() {
            if (houses.isEmpty()) gameTestFail("no house home cell was seen")
            for ((seed, ship) in houses) {
                val variant = NameEaterVillageStructure.houseVariant(ship.third)
                val house = TemplateBlocks.load(level.server.structureManager, variant.id) ?: gameTestFail("no house template ${variant.id}")
                val origin = ship.second.subtract(variant.home)
                val holes = ArrayList<String>()
                for (x in 0 until house.sizeX) for (z in 0 until house.sizeZ) {
                    val pad = origin.offset(x, 0, z)
                    // A sand or gravel column can fall out of the fragment after the fill, so an unsupported pad cell is by design.
                    if (level.getBlockState(pad).isAir && !level.getBlockState(pad.below()).isAir) holes.add(holeDetail(house, origin, x, z))
                }
                if (holes.isNotEmpty()) {
                    gameTestFail("house $seed (ship ${ship.first}, template origin $origin, ${house.sizeX}x${house.sizeZ}) pad has ${holes.size} holes: ${holes.take(MAX_FAULTS)}")
                }
                for (x in 0 until house.sizeX) for (z in 0 until house.sizeZ) {
                    for (y in 0 until house.sizeY) {
                        val at = origin.offset(x, y, z)
                        val wanted = house.states[house.index(x, y, z)]
                        val placed = level.getBlockState(at)
                        when {
                            wanted == null -> if (placed.isAir) gameTestFail("house $seed leaves its structure void at $at empty")
                            wanted.isAir || wanted.`is`(Blocks.GRASS_BLOCK) ->
                                if (y > 0 && !placed.isAir && !placed.`is`(EKBlocks.YGANN_BARNACLE.get())) gameTestFail("house $seed plot is not level: ${placed.block} above the pad at $at")
                            wanted.`is`(Blocks.GRASS) || wanted.`is`(Blocks.TALL_GRASS) ->
                                if (placed.`is`(Blocks.GRASS) || placed.`is`(Blocks.TALL_GRASS)) gameTestFail("house $seed has template grass at $at")
                            placed.block != wanted.block -> gameTestFail("house $seed misses its ${wanted.block} at $at (found ${placed.block})")
                        }
                    }
                }
            }
        }


        /** Template cell, the template's column, and what the ship holds under and over the pad there. */
        private fun holeDetail(house: TemplateBlocks, origin: BlockPos, x: Int, z: Int): String {
            val template = (0 until minOf(HOLE_ROWS, house.sizeY)).map { y -> house.states[house.index(x, y, z)]?.block?.descriptionId ?: "null" }
            val column = (-HOLE_ROWS..HOLE_ROWS).map { dy -> "$dy=${level.getBlockState(origin.offset(x, dy, z)).block.descriptionId}" }
            val ground = (1..GROUND_SCAN).firstOrNull { !level.getBlockState(origin.offset(x, -it, z)).isAir }
            val edge = x == 0 || z == 0 || x == house.sizeX - 1 || z == house.sizeZ - 1
            return "cell ($x,$z)${if (edge) " edge" else ""} template rows 0..: $template ship: $column ground ${ground?.let { "$it below" } ?: "none within $GROUND_SCAN"}"
        }

        private class Span(val pair: FragmentPair, val taut: Double)
    }

    /**
     * A closed walk in Ygann world blocks: floor, walls, and a cross wall at [WALL_X] with a 1-wide 3-tall gap, empty or
     * holding [door]. Only the Name Eater's own goals and navigation move it; the test sets the walk target.
     */
    private class DoorRun(private val helper: GameTestHelper, private val door: Block?) {
        private val level: ServerLevel = ygann(helper)
        private val base = BlockPos(DOOR_X, DOOR_Y, DOOR_Z)
        private val area = ForcedArea(level, base, 1)
        private lateinit var eater: NameEaterEntity
        private var crossedAt = -1L
        private var opened = false
        private var startTick = 0L
        private val target = Vec3(base.x + END_X - HALF, base.y.toDouble(), base.z + HALF)

        fun run() {
            TestPlayer.removeLeftovers(level.server)
            for (old in level.getEntitiesOfClass(NameEaterEntity::class.java, AABB(base).inflate(CLEAN_RANGE))) old.discard()
            helper.startSequence()
                .thenWaitUntil { if (!area.ticking()) gameTestFail("Ygann chunks not ticking") }
                .thenExecute(::build)
                .thenWaitUntil {
                    step()
                    val done = if (door == Blocks.IRON_DOOR) level.gameTime - startTick >= IRON_WATCH_TICKS else crossedAt >= 0 && closedAgain()
                    if (!done) gameTestFail("walking: x %.2f, door open seen $opened".format(eater.x - base.x))
                }
                .thenExecute {
                    when (door) {
                        Blocks.IRON_DOOR -> {
                            if (crossedAt >= 0) gameTestFail("the Name Eater passed the iron door")
                            if (opened) gameTestFail("the iron door opened")
                        }
                        null -> Unit
                        else -> if (!opened) gameTestFail("the Name Eater passed without opening the door")
                    }
                    eater.discard()
                    area.release()
                }
                .thenSucceed()
        }

        private fun build() {
            for (x in -1..END_X + 1) for (y in -1..HEIGHT) for (z in -SIDE..SIDE) {
                val pos = base.offset(x, y, z)
                val shell = y == -1 || x == -1 || x == END_X + 1 || z == -SIDE || z == SIDE || y == HEIGHT
                val cross = x == WALL_X && !(z == 0 && y < DOORWAY_HEIGHT)
                level.setBlock(pos, if (shell || cross) Blocks.STONE.defaultBlockState() else Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS)
            }
            door?.let {
                val cell = base.offset(WALL_X, 0, 0)
                level.setBlock(cell, doorHalf(it, DoubleBlockHalf.LOWER), Block.UPDATE_CLIENTS)
                level.setBlock(cell.above(), doorHalf(it, DoubleBlockHalf.UPPER), Block.UPDATE_CLIENTS)
            }
            eater = EKEntities.NAME_EATER.get().create(level) ?: gameTestFail("no Name Eater was made")
            eater.moveTo(base.x + START_X + HALF, base.y.toDouble(), base.z + HALF, 0f, 0f)
            if (!level.addFreshEntity(eater)) gameTestFail("the Name Eater did not join the level")
            startTick = level.gameTime
        }

        private fun doorHalf(block: Block, half: DoubleBlockHalf): BlockState = block.defaultBlockState()
            .setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.EAST)
            .setValue(BlockStateProperties.DOUBLE_BLOCK_HALF, half)

        private fun doorOpen(): Boolean {
            val state = level.getBlockState(base.offset(WALL_X, 0, 0))
            return state.hasProperty(BlockStateProperties.OPEN) && state.getValue(BlockStateProperties.OPEN)
        }

        private fun closedAgain(): Boolean = door == null || (!doorOpen() && level.gameTime - crossedAt >= CLOSE_WAIT)

        private fun step() {
            if (doorOpen()) opened = true
            if (crossedAt < 0 && eater.x > base.x + WALL_X + 1) crossedAt = level.gameTime
            val nav = eater.navigation
            // The stroll goal may pick its own target; the test target wins again on the next repath.
            if ((level.gameTime - startTick) % REPATH_TICKS == 0L && nav.targetPos != BlockPos.containing(target)) {
                nav.moveTo(target.x, target.y, target.z, NameEaterEntity.STROLL_SPEED)
            }
        }
    }

    private companion object {
        const val VILLAGE_X = 6000
        const val VILLAGE_Y = 120
        const val VILLAGE_Z = 6000
        const val VILLAGE_CHUNK_RADIUS = 6
        const val WATCHER_RISE = 60
        const val COMMAND_PERMISSION = 4
        const val VILLAGE_BUILD_TICKS = 10 * 60 * 20
        const val VILLAGE_HOLD_TICKS = 2 * 60 * 20
        const val VILLAGE_MARGIN = 600
        const val TAUT_GIVE = 1.05

        /** Block centre to staple hook, on each end. */
        const val HOOK_GIVE = 1.0
        const val MAX_SINK = 8.0
        const val MAX_FAULTS = 5
        const val HOLE_ROWS = 3
        const val GROUND_SCAN = 16
        const val HALF = 0.5

        const val DOOR_X = 3000
        const val DOOR_Y = 100
        const val DOOR_Z = 3000
        const val CLEAN_RANGE = 32.0
        const val END_X = 12
        const val START_X = 2
        const val WALL_X = 6
        const val SIDE = 2
        const val HEIGHT = 5
        const val DOORWAY_HEIGHT = 3
        const val REPATH_TICKS = 20L
        const val CLOSE_WAIT = 60L
        const val IRON_WATCH_TICKS = 400L
        const val WALK_TIMEOUT = 800
    }
}
