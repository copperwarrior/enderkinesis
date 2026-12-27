package org.shipwrights.enderkinesis.vine

import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import net.minecraft.core.BlockPos
import net.minecraft.nbt.CompoundTag
import org.joml.Vector3d
import org.junit.jupiter.api.Test
import org.valkyrienskies.core.api.chains.ChainId

class VineSleepTest {
    private fun anchor() = WoggakVineAnchor(VinePoint(BlockPos(0, 80, 0), Vector3d(0.5, 80.0, 0.5), null))

    private fun record(natural: Boolean = true) = VineRecord(
        42L, anchor(), WoggakVineAnchor(null), -1L, false, true, 12.0,
        strandNodes(0.5, 80.0, 0.5, 12.0, WORLDGEN_VINE_SPACING), IntArray(0), 0L,
        spacing = WORLDGEN_VINE_SPACING, natural = natural,
    )

    @Test
    fun `a worldgen record is natural and keeps its spacing and shape over a save`() {
        val nodes = strandNodes(0.5, 80.0, 0.5, 12.0, WORLDGEN_VINE_SPACING)
        val made = RealVine(anchor().point!!, null, nodes, 12.0).toRecord(13L)
        made.natural shouldBe true
        made.spacing shouldBe WORLDGEN_VINE_SPACING
        val saved = VineRecord.load(made.save()).shouldNotBeNull()
        saved.natural shouldBe true
        saved.spacing shouldBe WORLDGEN_VINE_SPACING
        saved.positions.toList() shouldBe nodes.toList()
        VineRecord.load(record(natural = false).save())?.natural shouldBe false
    }

    @Test
    fun `a saved live vine keeps its natural flag and spacing`() {
        val data = WoggakVineData()
        val vine = WoggakVine(1L, ChainId(2L), anchor(), WoggakVineAnchor(null), spacing = WORLDGEN_VINE_SPACING)
        vine.natural = true
        // Only ship-held vines are saved in the level data; the flag still goes with them.
        val shipAnchor = WoggakVineAnchor(VinePoint(BlockPos(0, 80, 0), Vector3d(0.5, 80.0, 0.5), 5L))
        val held = WoggakVine(3L, ChainId(4L), shipAnchor, WoggakVineAnchor(null), spacing = WORLDGEN_VINE_SPACING)
        held.natural = true
        data.add(vine)
        data.add(held)
        val loaded = WoggakVineData.load(data.save(CompoundTag()), now = 1000L)
        loaded.vine(1L) shouldBe null
        loaded.vine(3L).shouldNotBeNull().natural shouldBe true
        loaded.vine(3L)!!.spacing shouldBe WORLDGEN_VINE_SPACING
    }

    @Test
    fun `use clears the natural flag for good, and only a natural vine may sleep`() {
        val data = WoggakVineData()
        val vine = WoggakVine(1L, ChainId(2L), anchor(), WoggakVineAnchor(null), spacing = WORLDGEN_VINE_SPACING)
        vine.natural = true
        data.add(vine)
        data.sleep.scanVines(data)
        data.sleep.canSleep(data, vine) shouldBe true
        data.touch(vine)
        vine.natural shouldBe false
        vine.spacing shouldBe WORLDGEN_VINE_SPACING
        data.sleep.canSleep(data, vine) shouldBe false
    }
}
