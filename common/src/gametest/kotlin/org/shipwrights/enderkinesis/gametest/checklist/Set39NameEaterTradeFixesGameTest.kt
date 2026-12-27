// TEMPORARY checklist GameTests: delete when the set is signed off
package org.shipwrights.enderkinesis.gametest.checklist

import net.minecraft.gametest.framework.GameTest
import net.minecraft.gametest.framework.GameTestHelper
import net.minecraft.world.entity.ExperienceOrb
import net.minecraft.world.level.GameType
import net.minecraft.world.level.Level
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec3
import org.shipwrights.enderkinesis.entity.restoreOwner
import org.shipwrights.enderkinesis.gametest.gameTestFail

/** Set 39: Name Eater trade fixes. Each test has its own batch, as eaten names and open trades are server-wide. */
class Set39NameEaterTradeFixesGameTest {

    @GameTest(template = PAD, batch = "ck39_xp", timeoutTicks = TIMEOUT)
    fun oneXpAddPerTrade(helper: GameTestHelper) {
        val t = TradeScene(helper)
        helper.startSequence()
            .thenWaitUntil { if (!t.scene.ready()) gameTestFail("Ygann chunks not ticking") }
            .thenExecute {
                t.setUp(eatPrey = false)
                val menu = t.open()
                val index = t.firstPlainOffer(menu)
                val gain = menu.offers[index].xp
                val before = t.eater.villagerXp
                buy(t.trader.player, menu, index)
                if (t.eater.villagerXp != before + gain) gameTestFail("one trade of $gain XP gave ${t.eater.villagerXp - before}")
                t.scene.close()
            }
            .thenSucceed()
    }

    /** Trades the first level's offers in order; the level rises on exactly the trade whose XP reaches the table's mark. */
    @GameTest(template = PAD, batch = "ck39_level", timeoutTicks = TIMEOUT)
    fun levelRisesOnTheRightTrade(helper: GameTestHelper) {
        val t = TradeScene(helper)
        helper.startSequence()
            .thenWaitUntil { if (!t.scene.ready()) gameTestFail("Ygann chunks not ticking") }
            .thenExecute {
                t.setUp(eatPrey = false)
                val menu = t.open()
                val firstLevel = t.table.levels.first().trades.size
                var xp = t.eater.villagerXp
                repeat(firstLevel) { n ->
                    val index = t.firstPlainOffer(menu)
                    xp += menu.offers[index].xp
                    buy(t.trader.player, menu, index)
                    val want = t.table.levelForXp(xp)
                    if (t.merchantLevel() != want) gameTestFail("after trade ${n + 1} (XP $xp) the level is ${t.merchantLevel()}, not $want")
                }
                t.scene.close()
            }
            .thenSucceed()
    }

    @GameTest(template = PAD, batch = "ck39_restore", timeoutTicks = TIMEOUT)
    fun restoreTagGivesNoXp(helper: GameTestHelper) {
        val t = TradeScene(helper)
        helper.startSequence()
            .thenWaitUntil { if (!t.scene.ready()) gameTestFail("Ygann chunks not ticking") }
            .thenExecute { t.setUp(eatPrey = true) }
            .thenIdle(TradeScene.EAT_WAIT)
            .thenExecute {
                val prey = t.prey?.player ?: gameTestFail("no prey")
                if (!isEaten(t.scene.server, prey)) gameTestFail("set-up: the name was not eaten")
                val menu = t.open()
                val index = menu.offers.indexOfFirst { it.restoreOwner() == prey.uuid }
                if (index < 0) gameTestFail("no restore tag for the eaten name")
                val eaterXp = t.eater.villagerXp
                val playerXp = t.trader.player.totalExperience
                buy(t.trader.player, menu, index)
                if (t.eater.villagerXp != eaterXp) gameTestFail("the restore tag gave the Name Eater ${t.eater.villagerXp - eaterXp} XP")
                if (t.trader.player.totalExperience != playerXp) gameTestFail("the restore tag gave the player XP")
                if (t.scene.level.getEntitiesOfClass(ExperienceOrb::class.java, AABB(t.eater.blockPosition()).inflate(ORB_RANGE)).isNotEmpty()) {
                    gameTestFail("the restore tag dropped XP orbs")
                }
                if (isEaten(t.scene.server, prey)) gameTestFail("the bought tag did not give the name back")
                t.scene.close()
            }
            .thenSucceed()
    }

    @GameTest(template = PAD, batch = "ck39_close_death", timeoutTicks = TIMEOUT)
    fun screenClosesWhenEaterDies(helper: GameTestHelper) = closesWhen(helper) { it.eater.kill() }

    @GameTest(template = PAD, batch = "ck39_close_discard", timeoutTicks = TIMEOUT)
    fun screenClosesWhenEaterIsDiscarded(helper: GameTestHelper) = closesWhen(helper) { it.eater.discard() }

    @GameTest(template = PAD, batch = "ck39_close_player_death", timeoutTicks = TIMEOUT)
    fun screenClosesWhenTraderDies(helper: GameTestHelper) = closesWhen(helper) { it.trader.player.kill() }

    @GameTest(template = PAD, batch = "ck39_close_dimension", timeoutTicks = TIMEOUT)
    fun screenClosesWhenTraderChangesDimension(helper: GameTestHelper) = closesWhen(helper) {
        val overworld = it.scene.server.getLevel(Level.OVERWORLD) ?: gameTestFail("no overworld")
        it.trader.moveTo(overworld, helper.absoluteVec(Vec3(1.5, 2.0, 1.5)))
    }

    @GameTest(template = PAD, batch = "ck39_close_reach", timeoutTicks = TIMEOUT)
    fun screenClosesBeyondEightBlocks(helper: GameTestHelper) = closesWhen(helper) {
        it.trader.moveTo(it.scene.level, it.scene.at(BEYOND_REACH))
    }

    /** A Name Eater outside Ygann blinks away on its first tick; an open trade with it must close too. */
    @GameTest(template = PAD, batch = "ck39_close_out_of_ygann", timeoutTicks = TIMEOUT)
    fun screenClosesWhenEaterIsOutsideYgann(helper: GameTestHelper) {
        val scene = EaterScene(helper, TradeScene.SPOT)
        lateinit var trader: TestPlayer
        helper.startSequence()
            .thenExecute {
                val level = helper.level
                val eater = scene.stillEater(target = level, at = helper.absoluteVec(Vec3(1.5, 2.0, 1.5)))
                trader = TestPlayer.join(level, helper.absoluteVec(Vec3(3.5, 2.0, 1.5)), "trader", GameType.SURVIVAL)
                trader.wearHood()
                // Opened before the Name Eater's first tick, which is the tick it leaves on.
                trader.openTrade(eater)
            }
            .thenWaitUntil { if (trader.tradeOpen()) gameTestFail("the trade screen stays open") }
            .thenExecute {
                trader.leave()
                scene.close()
            }
            .thenSucceed()
    }

    private fun closesWhen(helper: GameTestHelper, cause: (TradeScene) -> Unit) {
        val t = TradeScene(helper)
        helper.startSequence()
            .thenWaitUntil { if (!t.scene.ready()) gameTestFail("Ygann chunks not ticking") }
            .thenExecute {
                t.setUp(eatPrey = false)
                t.open()
            }
            .thenIdle(2)
            .thenExecute {
                if (!t.trader.tradeOpen()) gameTestFail("set-up: the trade screen closed by itself")
                cause(t)
            }
            .thenWaitUntil { if (t.trader.tradeOpen()) gameTestFail("the trade screen stays open") }
            .thenExecute { t.scene.close() }
            .thenSucceed()
    }

    private companion object {
        const val TIMEOUT = 300
        const val ORB_RANGE = 8.0
        const val BEYOND_REACH = 10.0
    }
}
