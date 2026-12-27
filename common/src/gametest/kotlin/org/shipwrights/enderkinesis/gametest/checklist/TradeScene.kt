// TEMPORARY checklist GameTests: delete when the set is signed off
package org.shipwrights.enderkinesis.gametest.checklist

import net.minecraft.core.BlockPos
import net.minecraft.gametest.framework.GameTestHelper
import net.minecraft.nbt.CompoundTag
import net.minecraft.world.level.GameType
import org.shipwrights.enderkinesis.entity.NameEaterEntity
import org.shipwrights.enderkinesis.entity.NameEaterMenu
import org.shipwrights.enderkinesis.entity.NameEaterTradeTable
import org.shipwrights.enderkinesis.entity.NameEaterTrades
import org.shipwrights.enderkinesis.entity.isNameRestore
import org.shipwrights.enderkinesis.gametest.gameTestFail

/** Set-up of the trade tests: a still Name Eater, a hooded trader beside it, and an optional prey whose name it eats. */
internal class TradeScene(helper: GameTestHelper) {
    val scene = EaterScene(helper, SPOT)
    lateinit var eater: NameEaterEntity
    lateinit var trader: TestPlayer
    var prey: TestPlayer? = null

    val table: NameEaterTradeTable get() = NameEaterTrades.table ?: gameTestFail("no Name Eater trade table is loaded")

    /** Spawns the Name Eater and the trader; with [eatPrey], the Name Eater starts eating a prey's name. */
    fun setUp(eatPrey: Boolean) {
        eater = scene.stillEater()
        trader = scene.player("trader", GameType.SURVIVAL, TRADER_DX)
        trader.wearHood()
        if (eatPrey) {
            val p = scene.player("prey", GameType.SURVIVAL, -PREY_DX)
            prey = p
            eater.startEat(p.player)
        }
    }

    fun open(): NameEaterMenu = trader.openTrade(eater)

    fun menu(): NameEaterMenu = trader.player.containerMenu as? NameEaterMenu ?: gameTestFail("the trade screen is not open")

    fun merchantLevel(): Int = eater.saveWithoutId(CompoundTag()).getInt(MERCHANT_LEVEL_TAG)

    fun firstPlainOffer(menu: NameEaterMenu): Int =
        menu.offers.indexOfFirst { !it.isNameRestore() && !it.isOutOfStock }.takeIf { it >= 0 } ?: gameTestFail("no plain offer")

    companion object {
        val SPOT = BlockPos(-3000, 100, 3100)
        const val TRADER_DX = 2.0
        const val PREY_DX = 1.5

        /** The eat clip plus a margin. */
        const val EAT_WAIT = NameEaterEntity.EAT_TICKS + 5
        private const val MERCHANT_LEVEL_TAG = "MerchantLevel"
    }
}
