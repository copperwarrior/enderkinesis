// TEMPORARY checklist GameTests: delete when the set is signed off
package org.shipwrights.enderkinesis.gametest.checklist

import net.minecraft.gametest.framework.GameTest
import net.minecraft.gametest.framework.GameTestHelper
import net.minecraft.world.entity.Entity
import net.minecraft.world.level.GameType
import org.shipwrights.enderkinesis.entity.NameEaterEntity
import org.shipwrights.enderkinesis.entity.NameEaterMenu
import org.shipwrights.enderkinesis.entity.releaseEatenName
import org.shipwrights.enderkinesis.entity.restoreOwner
import org.shipwrights.enderkinesis.gametest.gameTestFail

/** Set 37: Name Eater live trades. Each test has its own batch, as eaten names and open trades are server-wide. */
class Set37NameEaterLiveTradesGameTest {

    /** A name freed while the screen is open (the release command's path) sells out in place; no offer moves. */
    @GameTest(template = PAD, batch = "ck37_freed", timeoutTicks = TIMEOUT)
    fun freedNameSellsOutAndListStaysStable(helper: GameTestHelper) {
        val t = TradeScene(helper)
        lateinit var before: List<String>
        var restoreAt = -1
        helper.startSequence()
            .thenWaitUntil { if (!t.scene.ready()) gameTestFail("Ygann chunks not ticking") }
            .thenExecute { t.setUp(eatPrey = true) }
            .thenIdle(TradeScene.EAT_WAIT)
            .thenExecute {
                val prey = t.prey?.player ?: gameTestFail("no prey")
                val menu = t.open()
                before = offerKeys(menu)
                restoreAt = menu.offers.indexOfFirst { it.restoreOwner() == prey.uuid }
                if (restoreAt < 0) gameTestFail("set-up: no restore tag for the eaten name")
                if (!t.scene.server.releaseEatenName(prey.uuid)) gameTestFail("set-up: the release found no eaten name")
                checkStable(t.menu(), before, restoreAt)
            }
            // The Name Eater drops the freed name on its next hold check; the open list must still not move.
            .thenIdle(HOLD_CHECK_WAIT)
            .thenExecute {
                checkStable(t.menu(), before, restoreAt)
                t.scene.close()
            }
            .thenSucceed()
    }

    /** Own name, stray names and live refreshes never list one player's name twice. */
    @GameTest(template = PAD, batch = "ck37_duplicates", timeoutTicks = TIMEOUT)
    fun noNameIsListedTwice(helper: GameTestHelper) {
        val t = TradeScene(helper)
        lateinit var away: NameEaterEntity
        lateinit var third: NameEaterEntity
        lateinit var strayPrey: TestPlayer
        lateinit var latePrey: TestPlayer
        helper.startSequence()
            .thenWaitUntil { if (!t.scene.ready()) gameTestFail("Ygann chunks not ticking") }
            .thenExecute {
                t.setUp(eatPrey = true)
                away = t.scene.stillEater(dx = AWAY_DX)
                strayPrey = t.scene.player("stray", GameType.SURVIVAL, AWAY_DX + TradeScene.PREY_DX)
                away.startEat(strayPrey.player)
            }
            .thenIdle(TradeScene.EAT_WAIT)
            .thenExecute {
                // An unloaded holder: its name becomes a stray tag that any Name Eater sells.
                away.remove(Entity.RemovalReason.UNLOADED_TO_CHUNK)
                checkDistinct(t.open(), "first open", strayPrey)
                third = t.scene.stillEater(dx = -AWAY_DX)
                latePrey = t.scene.player("late", GameType.SURVIVAL, -AWAY_DX - TradeScene.PREY_DX)
                third.startEat(latePrey.player)
            }
            .thenIdle(TradeScene.EAT_WAIT)
            .thenExecute {
                checkDistinct(t.menu(), "after a live refresh", strayPrey)
                t.trader.player.closeContainer()
                third.remove(Entity.RemovalReason.UNLOADED_TO_CHUNK)
                checkDistinct(t.open(), "after a reopen", strayPrey)
                t.scene.close()
            }
            .thenSucceed()
    }

    /** A level reached while the screen is open appends its roll at the end; earlier offers keep their index. */
    @GameTest(template = PAD, batch = "ck37_level", timeoutTicks = TIMEOUT)
    fun newLevelAppendsAtTheEnd(helper: GameTestHelper) {
        val t = TradeScene(helper)
        helper.startSequence()
            .thenWaitUntil { if (!t.scene.ready()) gameTestFail("Ygann chunks not ticking") }
            .thenExecute {
                t.setUp(eatPrey = false)
                val menu = t.open()
                val table = t.table
                if (table.levels.size < 2) gameTestFail("the trade table has one level; nothing can append")
                val before = offerKeys(menu)
                repeat(LEVEL_UP_BUYS) { if (t.merchantLevel() < 2) buy(t.trader.player, menu, t.firstPlainOffer(menu)) }
                if (t.merchantLevel() < 2) gameTestFail("set-up: the first level's trades did not reach level 2")
                val after = offerKeys(menu)
                if (after.take(before.size) != before) gameTestFail("earlier offers moved: $before -> $after")
                val added = after.drop(before.size)
                val second = table.levels[1]
                if (added.size !in second.minOffers..second.maxOffers) {
                    gameTestFail("appended $added, expected ${second.minOffers}..${second.maxOffers} level-2 trades")
                }
                t.scene.close()
            }
            .thenSucceed()
    }

    private fun checkStable(menu: NameEaterMenu, before: List<String>, restoreAt: Int) {
        val now = offerKeys(menu)
        if (now != before) gameTestFail("the open list changed: $before -> $now")
        if (!menu.offers[restoreAt].isOutOfStock) gameTestFail("the freed name's tag is not sold out")
    }

    private fun checkDistinct(menu: NameEaterMenu, step: String, stray: TestPlayer) {
        val owners = menu.offers.mapNotNull { it.restoreOwner() }
        if (owners.size != owners.toSet().size) gameTestFail("$step: a name is listed twice: $owners")
        if (stray.player.uuid !in owners) gameTestFail("$step: the stray name is not listed")
    }

    private companion object {
        const val TIMEOUT = 400
        // Two level-1 offers of 8 uses, more than the level-2 XP needs.
        const val LEVEL_UP_BUYS = 16
        const val AWAY_DX = 5.0

        /** NameEaterEntity checks a held name once a second. */
        const val HOLD_CHECK_WAIT = 25
    }
}
