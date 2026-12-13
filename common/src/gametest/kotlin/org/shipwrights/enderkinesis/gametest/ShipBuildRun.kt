package org.shipwrights.enderkinesis.gametest

import com.mojang.logging.LogUtils
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.gametest.framework.GameTestAssertException
import net.minecraft.gametest.framework.GameTestHelper
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.entity.ChestBlockEntity
import net.minecraft.world.level.levelgen.structure.BoundingBox
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec3
import org.shipwrights.enderkinesis.blockentity.DraftingTableBlockEntity
import org.shipwrights.enderkinesis.construction.BuildJob
import org.shipwrights.enderkinesis.construction.BuildJobs
import org.shipwrights.enderkinesis.construction.PlanRef
import org.shipwrights.enderkinesis.construction.PlanSections
import org.shipwrights.enderkinesis.construction.PlanStorage
import org.shipwrights.enderkinesis.construction.TABLE_SUPPLY_RADIUS
import org.shipwrights.enderkinesis.construction.TablePlacement
import org.shipwrights.enderkinesis.construction.buildAt
import org.shipwrights.enderkinesis.construction.choosePlan
import org.shipwrights.enderkinesis.construction.crewCentre
import org.shipwrights.enderkinesis.construction.crewRadius
import org.shipwrights.enderkinesis.construction.placePlan
import org.shipwrights.enderkinesis.construction.summary
import org.shipwrights.enderkinesis.construction.tableRefusal
import org.shipwrights.enderkinesis.entity.ConstriliarEntity
import org.shipwrights.enderkinesis.registry.EKItems
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.IShipObjectWorldServerProvider

/**
 * One run of the ship build test. Every step goes through the code a player's click runs: item use for the table and
 * the Scroll of Animation, the entity click for the Clawhod, the sketchbook pick, the placement screen and Build.
 */
internal class ShipBuildRun(private val helper: GameTestHelper) {
    private val level: ServerLevel = helper.level
    private val logTail = BuildLogTail.install()
    private val contacts = WalkerContacts.install()
    private val walkerCount = TestPlan.walkers()
    private val tablePos = helper.absolutePos(Yard.TABLE)
    private lateinit var placement: TablePlacement
    private lateinit var builder: MockBuilder
    private lateinit var plan: PlanRef
    private lateinit var sections: PlanSections
    private lateinit var walkerBodies: List<BlockPos>
    private lateinit var walkers: List<ConstriliarEntity>
    private var job: BuildJob? = null
    private var buildStartTick = 0L
    private var ended: String? = null
    private var builtEarly = false
    private var watchdog: Thread? = null

    // One instance: the wait throws it each tick, and the message is built only when the test reports it.
    private val stillRunning = object : GameTestAssertException("the build is still running") {
        override val message: String get() = "the build did not finish in $BUILD_TIME_LIMIT_TICKS ticks\n${report()}"
    }

    // GameTest steps run on the server thread.
    @OptIn(GameTickOnly::class)
    fun setUp() {
        // VS2 falls back to a dummy ship world when its pipeline did not start; only the server's own field tells.
        if ((level.server as? IShipObjectWorldServerProvider)?.shipObjectWorld == null) {
            gameTestFail("VS2 did not start its ship world on the GameTest server")
        }
        for (x in 0 until Yard.SIZE_X) for (z in 0 until Yard.SIZE_Z) helper.setBlock(x, Yard.FLOOR_Y, z, Blocks.STONE)
        startWatchdog()
        builder = MockBuilder.join(level, helper.absoluteVec(Yard.BUILDER))
        builder.useItemOn(EKItems.DRAFTING_TABLE_ITEM.get(), tablePos.below(), Direction.UP)
        if (table() == null) gameTestFail("the drafting table item placed no table at ${tablePos.toShortString()}")
        val id = TestPlan.id()
        plan = importPlan(level.server, builder.player, id)
        sections = PlanStorage.sections(level.server, plan) ?: gameTestFail("the stored plan $id has no sections")
        val offset = TestPlan.offset() ?: TestPlan.derivedOffset(plan.size)
        TestPlan.requireInReach(offset, plan.size)
        placement = TestPlan.placementOf(offset)
        walkerBodies = walkerBodiesFor(id)
        LOG.info(
            "[EkGameTest] plan {} size {} offset {} walkers {}",
            id, plan.size.toShortString(), placement.offset.toShortString(), walkerBodies.joinToString { it.toShortString() },
        )
        loadPlan()
        stockSupplies()
        walkers = walkerBodies.map(::animateWalker)
    }

    private fun startWatchdog() {
        val serverThread = Thread.currentThread()
        val server = level.server
        val watchdog = Thread({
            try {
                Thread.sleep(WALL_CLOCK_LIMIT_SECONDS * MILLIS_PER_SECOND)
            } catch (_: InterruptedException) {
                return@Thread
            }
            val stack = serverThread.stackTrace.joinToString("\n  ") { it.toString() }
            LOG.error("[EkGameTest] no result after {} s; server thread:\n  {}", WALL_CLOCK_LIMIT_SECONDS, stack)
            // The server thread is stuck, so the spark command runs from here; halt skips every shutdown hook.
            try {
                server.stopSparkProfile(onServerThread = false)
            } finally {
                Runtime.getRuntime().halt(WATCHDOG_EXIT_CODE)
            }
        }, "ek-gametest-watchdog")
        watchdog.isDaemon = true
        watchdog.start()
        this.watchdog = watchdog
    }

    /**
     * East of the plan box with [Yard.WALKER_GAP] free cells, at [Yard.WALKER_BODY] when the table's crew reach
     * takes its Clawhod there, else next to the box; test-relative.
     */
    private fun walkerBodyFor(id: ResourceLocation): BlockPos {
        val box = placement.box(Yard.TABLE, plan.size)
        val near = BlockPos(box.maxX() + Yard.WALKER_GAP, Yard.WALKER_BODY.y, Yard.WALKER_BODY.z)
        val usual = BlockPos(maxOf(Yard.WALKER_BODY.x, near.x), near.y, near.z)
        val body = if (inCrewReach(usual, box)) usual else near
        if (body.x >= Yard.SIZE_X - 1) gameTestFail("no room for the walker east of plan $id: box $box ends at x ${box.maxX()}")
        if (!inCrewReach(body, box)) {
            gameTestFail("the walker's Clawhod at x ${body.x} is beyond the crew reach ${crewRadius(plan.size)} of plan $id")
        }
        return body
    }

    /** [walkerBodyFor] for the first walker, then [Yard.WALKER_Z_STEPS] along z, each in the yard and in crew reach. */
    private fun walkerBodiesFor(id: ResourceLocation): List<BlockPos> {
        val first = walkerBodyFor(id)
        val box = placement.box(Yard.TABLE, plan.size)
        return Yard.WALKER_Z_STEPS.take(walkerCount).map { dz ->
            val body = first.offset(0, 0, dz)
            if (body.z !in 1 until Yard.SIZE_Z - 1) gameTestFail("walker at z ${body.z} is outside the yard")
            if (!inCrewReach(body, box)) gameTestFail("the walker's Clawhod at ${body.toShortString()} is beyond the crew reach of plan $id")
            body
        }
    }

    // The Clawhod rides on the walker's back plate, one cell above the body.
    private fun inCrewReach(body: BlockPos, box: BoundingBox): Boolean =
        Vec3.atCenterOf(body.above()).distanceTo(crewCentre(box)) <= crewRadius(plan.size)

    private fun table(): DraftingTableBlockEntity? = level.getBlockEntity(tablePos) as? DraftingTableBlockEntity

    private fun loadPlan() {
        level.choosePlan(builder.player, tablePos, plan)
        level.placePlan(builder.player, tablePos, placement)
        val table = table() ?: gameTestFail("the drafting table is gone")
        if (table.plan?.hash != plan.hash) gameTestFail("the sketchbook pick did not load ${plan.name}")
        if (table.placement != placement) {
            gameTestFail("the placement screen refused $placement: ${level.tableRefusal(tablePos, plan.size, placement)}")
        }
        val box = placement.box(tablePos, plan.size)
        val yard = BoundingBox.fromCorners(
            helper.absolutePos(BlockPos(0, Yard.FLOOR_Y + 1, 0)),
            helper.absolutePos(BlockPos(Yard.SIZE_X - 1, Yard.SIZE_Y, Yard.SIZE_Z - 1)),
        )
        val clear = listOf(tablePos, BlockPos.containing(helper.absoluteVec(Yard.BUILDER))) + walkerBodies.map(helper::absolutePos) +
            supplyCells()
        if (!yard.isInside(BlockPos(box.minX(), box.minY(), box.minZ())) || !yard.isInside(BlockPos(box.maxX(), box.maxY(), box.maxZ())) ||
            clear.any { box.isInside(it) }
        ) {
            gameTestFail("the yard layout does not fit the plan box $box (size ${plan.size})")
        }
    }

    private fun yardBox(): AABB = AABB(
        helper.absolutePos(BlockPos(0, Yard.FLOOR_Y, 0)),
        helper.absolutePos(BlockPos(Yard.SIZE_X, Yard.SIZE_Y + 1, Yard.SIZE_Z)),
    )

    /** The chest cells within the table's supply radius, nearest-first by [Yard.SUPPLY_Z] order. */
    private fun supplyCells(): List<BlockPos> {
        val tableMiddle = Vec3.atCenterOf(tablePos)
        return Yard.SUPPLY_Z.map { helper.absolutePos(BlockPos(Yard.SUPPLY_X, Yard.TABLE.y, it)) }
            .filter { Vec3.atCenterOf(it).distanceTo(tableMiddle) <= TABLE_SUPPLY_RADIUS }
    }

    private fun stockSupplies() {
        val materials = planMaterials(sections)
        for (cell in materials.refused) LOG.info("[EkGameTest] skip refused plan cell {} (the job never builds it)", cell)
        val stacks = materials.stacks()
        if (stacks.isEmpty()) gameTestFail("plan ${plan.name} costs no items; nothing to supply")
        val cells = supplyCells()
        val room = cells.size * CHEST_SLOTS
        if (stacks.size > room) gameTestFail("plan ${plan.name} needs ${stacks.size} stacks; the ${cells.size} supply chests hold $room")
        var next = 0
        for (cell in cells) {
            if (next == stacks.size) break
            level.setBlockAndUpdate(cell, Blocks.CHEST.defaultBlockState())
            val chest = level.getBlockEntity(cell) as? ChestBlockEntity ?: gameTestFail("no chest at ${cell.toShortString()}")
            for (slot in 0 until chest.containerSize) {
                if (next == stacks.size) break
                chest.setItem(slot, stacks[next++])
            }
        }
        if (next < stacks.size) gameTestFail("the ${cells.size} supply chests hold ${next} of ${stacks.size} stacks")
        LOG.info("[EkGameTest] stocked {} stacks for {}: {}", stacks.size, plan.name, materials.items)
    }

    private fun animateWalker(walkerBody: BlockPos): ConstriliarEntity {
        val body = helper.absolutePos(walkerBody)
        level.setBlockAndUpdate(body, Blocks.PURPUR_BLOCK.defaultBlockState())
        val result = builder.useItemOn(EKItems.SCROLL_OF_ANIMATION.get(), body, Direction.UP)
        if (!result.consumesAction()) gameTestFail("the Scroll of Animation did not animate the purpur block ($result)")
        return level.getEntitiesOfClass(ConstriliarEntity::class.java, AABB(body).inflate(1.0)).firstOrNull()
            ?: gameTestFail("no Constriliar woke at ${body.toShortString()}")
    }

    fun awaitWalkerShip() {
        if (walkers.any { !it.hasBackShip() }) throw GameTestAssertException("a walker has no VS2 back ship yet")
    }

    fun startBuild() = asTestFailure("startBuild") {
        for (walker in walkers) {
            val mounted = builder.interactWith(walker, EKItems.CLAWHOD_ITEM.get())
            if (!mounted.consumesAction()) gameTestFail("the walker at ${walker.blockPosition().toShortString()} did not take the Clawhod ($mounted)")
        }
        level.buildAt(builder.player, tablePos)
        val data = BuildJobs.get(level)
        val started = data.jobAt(tablePos)
            ?: gameTestFail("Build started no job: refusal=${level.tableRefusal(tablePos, plan.size, placement)}")
        val tableId = table()?.tableId ?: gameTestFail("the drafting table is gone")
        val crew = data.crewOf(tableId).size
        if (crew != walkerCount) gameTestFail("Build recruited $crew Clawhod(s) of $walkerCount\n${report()}")
        buildStartTick = helper.tick
        job = started
        LOG.info("[EkGameTest] build started at tick {}: {}", buildStartTick, started.summary())
    }

    /**
     * Waits on the job's own completion, or every [BUILT_CHECK_TICKS] on a world that already matches the plan; a job
     * that leaves the job list unfinished, or a lost walker, ends the wait.
     */
    fun awaitBuildEnd() {
        val job = job ?: return
        val elapsed = helper.tick - buildStartTick
        contacts.logHard(level, elapsed)
        if (elapsed > 0 && elapsed % PROGRESS_TICKS == 0L) {
            LOG.info(
                "[EkGameTest] progress t={} remaining={} {}", elapsed, checkPlanCells(level, sections, job.anchor).wrong,
                itemLedger(level, sections, job.anchor, supplyCells(), yardBox(), shortOnly = true),
            )
        }
        try {
            when {
                job.isFinished -> return
                (helper.tick - buildStartTick) % BUILT_CHECK_TICKS == 0L && planBuilt(level, sections, job.anchor) -> {
                    builtEarly = true
                    return
                }
                BuildJobs.get(level).job(job.id) !== job -> {
                    ended = "the build job ended before it finished: ${logTail?.lastJobEnd()}"
                    return
                }
                walkers.any { !it.isAlive } -> {
                    ended = "a walker is gone (${walkers.first { !it.isAlive }.removalReason})"
                    return
                }
            }
        } catch (e: RuntimeException) {
            ended = "the build check threw $e"
            return
        }
        throw stillRunning
    }

    fun verify() = asTestFailure("verify") {
        val job = job ?: return@asTestFailure
        try {
            ended?.let { gameTestFail("$it\n${report()}") }
            val cells = checkPlanCells(level, sections, job.anchor)
            if (cells.wrong > 0) gameTestFail("the job reports complete, but the world does not match the plan\n${report()}")
            LOG.info(
                "[EkGameTest] {} built in {} ticks (job finished={}, world check first={}) {}",
                plan.name, helper.tick - buildStartTick, job.isFinished, builtEarly, teamwork(),
            )
        } finally {
            // The hands and the walker stop at once; the job's own end may still be clearing up.
            if (BuildJobs.get(level).job(job.id) === job) BuildJobs.get(level).cancel(level, job.id)
            watchdog?.interrupt()
            contacts.uninstall()
            logTail?.uninstall()
            builder.leave()
        }
    }

    private fun report(): String = buildString {
        appendLine("elapsed: ${helper.tick - buildStartTick} build ticks, limit $BUILD_TIME_LIMIT_TICKS")
        val job = job
        if (job != null) appendLine("job: ${job.summary()} complete sections=${job.progress.completeCount}/${job.grid.count}")
        for (walker in walkers) {
            appendLine(
                "walker: at ${walker.blockPosition().toShortString()} alive=${walker.isAlive} " +
                    "backShip=${walker.hasBackShip()} sitting=${walker.isSitting()}",
            )
        }
        appendLine(teamwork())
        if (job != null && ::sections.isInitialized) {
            append(checkPlanCells(level, sections, job.anchor).describe(sections))
            appendLine(itemLedger(level, sections, job.anchor, supplyCells(), yardBox(), shortOnly = false))
        }
        append(logTail?.describe() ?: "no log capture: the logging back end is not log4j core\n")
    }

    /** The multi-walker numbers of the run: one line the run stats read. Hard contacts count when drained. */
    private fun teamwork(): String {
        contacts.logHard(level, helper.tick - buildStartTick)
        return "walkers=$walkerCount contacts=${contacts.count} hardContacts=${contacts.hardCount} " +
            BuildLogTail.COUNTED_REASONS.joinToString(" ") { "${it.lowercase()}=${logTail?.reasonCount(it) ?: -1}" }
    }

    // A sequence step catches only GameTestAssertException; any other exception escapes into the server tick.
    private inline fun asTestFailure(step: String, body: () -> Unit) {
        try {
            body()
        } catch (e: GameTestAssertException) {
            throw e
        } catch (e: RuntimeException) {
            LOG.error("[EkGameTest] {} threw", step, e)
            gameTestFail("$step threw $e")
        }
    }

    private companion object {
        val LOG = LogUtils.getLogger()
        const val MILLIS_PER_SECOND = 1000L
        const val WATCHDOG_EXIT_CODE = 3
        const val CHEST_SLOTS = 27
        const val BUILT_CHECK_TICKS = 20L
        const val PROGRESS_TICKS = 1200L
    }
}
