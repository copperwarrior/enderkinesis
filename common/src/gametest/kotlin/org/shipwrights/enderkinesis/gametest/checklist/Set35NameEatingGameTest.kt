// TEMPORARY checklist GameTests: delete when the set is signed off
package org.shipwrights.enderkinesis.gametest.checklist

import net.minecraft.core.BlockPos
import net.minecraft.gametest.framework.GameTest
import net.minecraft.gametest.framework.GameTestHelper
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.GameType
import org.shipwrights.enderkinesis.entity.EatenNameData
import org.shipwrights.enderkinesis.entity.NameEaterEntity
import org.shipwrights.enderkinesis.entity.eatenDisplayName
import org.shipwrights.enderkinesis.gametest.gameTestFail
import org.shipwrights.enderkinesis.registry.EKItems

/** Set 35: player name eating. Each test has its own batch, as eaten names are server-wide. */
class Set35NameEatingGameTest {

    @GameTest(template = PAD, batch = "ck35_eat", timeoutTicks = TIMEOUT)
    fun survivalPlayerNameIsEaten(helper: GameTestHelper) {
        val scene = EaterScene(helper, SPOT)
        lateinit var eater: NameEaterEntity
        lateinit var prey: TestPlayer
        helper.startSequence()
            .thenWaitUntil { if (!scene.ready()) gameTestFail("Ygann chunks not ticking") }
            .thenExecute {
                eater = scene.stillEater()
                prey = scene.player("prey", GameType.SURVIVAL, NEAR)
                eater.startEat(prey.player)
            }
            .thenIdle(EAT_WAIT)
            .thenExecute {
                val entry = EatenNameData.get(scene.server).book.entry(prey.player.uuid) ?: gameTestFail("the name was not eaten")
                if (entry.holder != eater.uuid) gameTestFail("the book holder is not the Name Eater that ate")
                if (eater.eatenName?.string != prey.player.gameProfile.name) gameTestFail("the Name Eater does not wear the name: ${eater.eatenName}")
                if (eatenDisplayName(prey.player) == null) gameTestFail("the eaten player still shows its name")
                scene.close()
            }
            .thenSucceed()
    }

    @GameTest(template = PAD, batch = "ck35_creative", timeoutTicks = TIMEOUT)
    fun creativePlayerKeepsName(helper: GameTestHelper) = refusedPrey(helper, GameType.CREATIVE, gear = null)

    @GameTest(template = PAD, batch = "ck35_hood", timeoutTicks = TIMEOUT)
    fun endCultHoodKeepsName(helper: GameTestHelper) = refusedPrey(helper, GameType.SURVIVAL, ItemStack(EKItems.END_CULT_HOOD.get()))

    @GameTest(template = PAD, batch = "ck35_crown", timeoutTicks = TIMEOUT)
    fun darkStarCrownKeepsName(helper: GameTestHelper) =
        refusedPrey(helper, GameType.SURVIVAL, ItemStack(EKItems.CROWN_OF_THE_DARK_STAR.get()))

    @GameTest(template = PAD, batch = "ck35_kill", timeoutTicks = TIMEOUT)
    fun killedEaterGivesNameBack(helper: GameTestHelper) = eatThenEnd(helper) { it.kill() }

    @GameTest(template = PAD, batch = "ck35_discard", timeoutTicks = TIMEOUT)
    fun discardedEaterGivesNameBack(helper: GameTestHelper) = eatThenEnd(helper) { it.discard() }

    /** One name has one eater: a second Name Eater cannot take a name that another one holds. */
    @GameTest(template = PAD, batch = "ck35_second", timeoutTicks = TIMEOUT)
    fun secondEaterCannotTakeHeldName(helper: GameTestHelper) {
        val scene = EaterScene(helper, SPOT)
        lateinit var first: NameEaterEntity
        lateinit var second: NameEaterEntity
        lateinit var prey: TestPlayer
        helper.startSequence()
            .thenWaitUntil { if (!scene.ready()) gameTestFail("Ygann chunks not ticking") }
            .thenExecute {
                first = scene.stillEater()
                second = scene.stillEater(dx = 2 * NEAR)
                prey = scene.player("prey", GameType.SURVIVAL, NEAR)
                first.startEat(prey.player)
            }
            .thenIdle(EAT_WAIT)
            .thenExecute { second.startEat(prey.player) }
            .thenIdle(EAT_WAIT)
            .thenExecute {
                if (second.eatenName != null) gameTestFail("the second Name Eater took a held name")
                if (EatenNameData.get(scene.server).book.entry(prey.player.uuid)?.holder != first.uuid) gameTestFail("the holder changed")
                scene.close()
            }
            .thenSucceed()
    }

    private fun refusedPrey(helper: GameTestHelper, mode: GameType, gear: ItemStack?) {
        val scene = EaterScene(helper, SPOT)
        lateinit var eater: NameEaterEntity
        lateinit var prey: TestPlayer
        helper.startSequence()
            .thenWaitUntil { if (!scene.ready()) gameTestFail("Ygann chunks not ticking") }
            .thenExecute {
                eater = scene.stillEater()
                prey = scene.player("prey", mode, NEAR)
                gear?.let { prey.player.setItemSlot(EquipmentSlot.HEAD, it) }
                eater.startEat(prey.player)
            }
            .thenIdle(EAT_WAIT)
            .thenExecute {
                if (isEaten(scene.server, prey.player)) gameTestFail("a protected name was eaten ($mode, $gear)")
                if (eater.eatenName != null) gameTestFail("the Name Eater wears a name it may not eat")
                scene.close()
            }
            .thenSucceed()
    }

    private fun eatThenEnd(helper: GameTestHelper, end: (NameEaterEntity) -> Unit) {
        val scene = EaterScene(helper, SPOT)
        lateinit var eater: NameEaterEntity
        lateinit var prey: TestPlayer
        helper.startSequence()
            .thenWaitUntil { if (!scene.ready()) gameTestFail("Ygann chunks not ticking") }
            .thenExecute {
                eater = scene.stillEater()
                prey = scene.player("prey", GameType.SURVIVAL, NEAR)
                eater.startEat(prey.player)
            }
            .thenIdle(EAT_WAIT)
            .thenExecute {
                if (!isEaten(scene.server, prey.player)) gameTestFail("set-up: the name was not eaten")
                end(eater)
            }
            .thenIdle(2)
            .thenExecute {
                if (isEaten(scene.server, prey.player)) gameTestFail("the name stays eaten after the Name Eater went")
                scene.close()
            }
            .thenSucceed()
    }

    private companion object {
        val SPOT = BlockPos(-3000, 100, 3000)
        const val NEAR = 1.5
        const val EAT_WAIT = NameEaterEntity.EAT_TICKS + 5
        const val TIMEOUT = 400
    }
}
