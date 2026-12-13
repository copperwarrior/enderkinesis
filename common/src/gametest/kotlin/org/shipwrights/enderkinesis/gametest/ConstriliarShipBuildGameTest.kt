package org.shipwrights.enderkinesis.gametest

import net.minecraft.core.BlockPos
import net.minecraft.core.Vec3i
import net.minecraft.gametest.framework.GameTest
import net.minecraft.gametest.framework.GameTestAssertException
import net.minecraft.gametest.framework.GameTestHelper
import net.minecraft.resources.ResourceLocation
import net.minecraft.world.level.block.Mirror
import net.minecraft.world.level.block.Rotation
import net.minecraft.world.phys.Vec3
import org.shipwrights.enderkinesis.construction.TablePlacement

/** The only time limit of the ship build test: 30 in-game minutes, set-up included. */
const val BUILD_TIME_LIMIT_TICKS = 30 * 60 * 20

/** Real-time limit. Ticks cannot catch a server thread that stalls inside one tick. */
const val WALL_CLOCK_LIMIT_SECONDS = 40L * 60

private const val TEMPLATE = "enderkinesis_gametest:build_yard"

/**
 * The build yard, in test-relative cells. GameTest y 1 is the bottom layer of the template. The plan box starts at
 * x [PLAN_WEST_X], centred on z 28, floor y 2; the supplies, table and builder stand west of it, the walker east of it.
 */
internal object Yard {
    const val SIZE_X = 48
    const val SIZE_Y = 40
    const val SIZE_Z = 56
    const val FLOOR_Y = 1
    val TABLE = BlockPos(15, 2, 28)

    // The walker follows its owner, so it also stays within the crew reach (1.5 plan radii) near the builder.
    val BUILDER = Vec3(8.5, 2.0, 28.5)
    const val PLAN_WEST_X = 19
    val WALKER_BODY = BlockPos(38, 2, 28)

    // The walker body needs a free cell between it and the plan box.
    const val WALKER_GAP = 2

    // Walker n stands this far along z from the first: more than two leg spans apart, so none starts in contact.
    val WALKER_Z_STEPS = listOf(0, -6, 6, -12)
    const val SUPPLY_X = 11

    // One free cell between chests, so no two single chests join into a double chest.
    val SUPPLY_Z = listOf(28, 26, 30, 24, 32, 22, 34)
}

/** The plan one run builds: `-PekPlan` / `-Dek.gametest.plan`, and `-PekOffset` / `-Dek.gametest.offset` as "x,y,z". */
internal object TestPlan {
    const val PLAN_PROPERTY = "ek.gametest.plan"
    const val OFFSET_PROPERTY = "ek.gametest.offset"
    const val WALKERS_PROPERTY = "ek.gametest.walkers"
    private const val DEFAULT_PLAN = "roaming_end_ship"
    private const val AXES = 3

    /** A bare name ("sselith_globe" or "sselith_globe.nbt") means a structure file of this mod. */
    fun id(): ResourceLocation {
        val raw = System.getProperty(PLAN_PROPERTY)?.trim().orEmpty().ifEmpty { DEFAULT_PLAN }
        val full = if (':' in raw) raw else "enderkinesis:structures/${raw.removeSuffix(".nbt")}.nbt"
        return ResourceLocation.tryParse(full) ?: gameTestFail("-D$PLAN_PROPERTY=$raw is no resource id")
    }

    /** How many walkers, each with a Clawhod, build the plan: `-PekWalkers` / `-Dek.gametest.walkers`, default 1. */
    fun walkers(): Int {
        val raw = System.getProperty(WALKERS_PROPERTY)?.trim().orEmpty()
        if (raw.isEmpty()) return 1
        val n = raw.toIntOrNull() ?: gameTestFail("-D$WALKERS_PROPERTY=$raw is not a number")
        if (n !in 1..Yard.WALKER_Z_STEPS.size) gameTestFail("-D$WALKERS_PROPERTY=$n is not in 1..${Yard.WALKER_Z_STEPS.size}")
        return n
    }

    /** The table-to-plan offset given on the command line, or null to derive it from the plan size. */
    fun offset(): Vec3i? {
        val raw = System.getProperty(OFFSET_PROPERTY)?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val fields = raw.split(',')
        val parts = fields.mapNotNull { it.trim().toIntOrNull() }
        if (fields.size != AXES || parts.size != AXES) gameTestFail("-D$OFFSET_PROPERTY=$raw is not \"x,y,z\"")
        return Vec3i(parts[0], parts[1], parts[2])
    }

    /**
     * The plan box east of the table, centred on its z, floor on its y: west side on [Yard.PLAN_WEST_X], or nearer
     * the table when the Drafting Table's reach rule (1.5 plan radii, at least 8) refuses that. Bounded by the gap.
     */
    fun derivedOffset(size: Vec3i): Vec3i {
        for (west in Yard.PLAN_WEST_X downTo Yard.TABLE.x + 1) {
            val offset = Vec3i(west + (size.x - 1) / 2 - Yard.TABLE.x, 0, 0)
            if (placementOf(offset).inReach(size)) return offset
        }
        gameTestFail("no plan box east of the table is within the table's reach for plan size ${size.toShortString()}")
    }

    /** Fails before the run when the table would refuse [offset] as too far for a plan of [size]. */
    fun requireInReach(offset: Vec3i, size: Vec3i) {
        if (!placementOf(offset).inReach(size)) {
            gameTestFail("offset ${offset.toShortString()} is beyond the table's reach for plan size ${size.toShortString()}")
        }
    }

    fun placementOf(offset: Vec3i): TablePlacement = TablePlacement(offset, Rotation.NONE, Mirror.NONE)
}

internal fun gameTestFail(message: String): Nothing = throw GameTestAssertException(message)

class ConstriliarShipBuildGameTest {

    /** [TestPlan.walkers] Constriliars, each with a Clawhod, build the whole [TestPlan] from a drafting table, with VS2 physics. */
    @GameTest(template = TEMPLATE, timeoutTicks = BUILD_TIME_LIMIT_TICKS)
    fun buildsPlan(helper: GameTestHelper) {
        val run = ShipBuildRun(helper)
        run.setUp()
        helper.startSequence()
            .thenWaitUntil(run::awaitWalkerShip)
            .thenExecute(run::startBuild)
            .thenWaitUntil(run::awaitBuildEnd)
            .thenExecute(run::verify)
            .thenSucceed()
    }
}
