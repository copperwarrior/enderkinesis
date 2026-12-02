package org.shipwrights.enderkinesis.construction

import io.kotest.matchers.shouldBe
import net.minecraft.SharedConstants
import net.minecraft.core.BlockPos
import net.minecraft.server.Bootstrap
import net.minecraft.world.level.block.Blocks
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class WorkerPickTest {

    @BeforeAll
    fun bootstrap() {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
    }

    @Test
    fun `every section must end a pass before the search counts as complete`() {
        val pick = WorkerPick(BuildPattern.SCAN)
        repeat(3) { pick.passEnded(3) shouldBe false }
        pick.searchedAll shouldBe false
        pick.passEnded(3) shouldBe true
        pick.searchedAll shouldBe true
    }

    @Test
    fun `pass ends add up across pick calls`() {
        val pick = WorkerPick(BuildPattern.SCAN)
        pick.passEnded(2) shouldBe false
        pick.passEnded(2) shouldBe false
        // A second pick call: the scan budget ran out between the two, but the count stays.
        pick.passEnded(2) shouldBe true
    }

    @Test
    fun `a find starts the count again`() {
        val pick = WorkerPick(BuildPattern.SCAN)
        pick.passEnded(1) shouldBe false
        pick.found() shouldBe true
        pick.passEnded(1) shouldBe false
        pick.passEnded(1) shouldBe true
    }

    @Test
    fun `a restart after the carrier moves needs every section to end a pass again`() {
        val pick = WorkerPick(BuildPattern.SCAN)
        repeat(2) { pick.passEnded(1) }
        pick.searchedAll shouldBe true
        pick.restartSearch()
        pick.passEnded(1) shouldBe false
        pick.passEnded(1) shouldBe true
    }

    @Test
    fun `a restart drops the far cell from the old reach`() {
        val pick = WorkerPick(BuildPattern.SCAN)
        pick.noteFar(BlockPos.asLong(1, 2, 3), Blocks.STONE.defaultBlockState(), build = true)
        pick.restartSearch()
        pick.farCell shouldBe NO_POS
        pick.farState shouldBe null
    }

    @Test
    fun `once complete every further pass end stays complete`() {
        val pick = WorkerPick(BuildPattern.SCAN)
        repeat(2) { pick.passEnded(1) }
        repeat(5) { pick.passEnded(1) shouldBe true }
    }

    @Test
    fun `a moving-gem restart keeps the round it began until that round ends`() {
        val pick = WorkerPick(BuildPattern.SCAN)
        pick.restartMoving()
        pick.passEnded(1) shouldBe false
        // The next look on a moving gem: the open round goes on, so the search can end.
        pick.restartMoving()
        pick.passEnded(1) shouldBe true
        pick.restartMoving()
        pick.passEnded(1) shouldBe false
    }

    @Test
    fun `a find ends the moving round`() {
        val pick = WorkerPick(BuildPattern.SCAN)
        pick.restartMoving()
        pick.found() shouldBe true
        pick.passEnded(1) shouldBe false
        pick.restartMoving()
        pick.passEnded(1) shouldBe false
    }
}
