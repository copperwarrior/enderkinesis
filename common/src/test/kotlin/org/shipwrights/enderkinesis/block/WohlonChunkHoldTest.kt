package org.shipwrights.enderkinesis.block

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class WohlonChunkHoldTest {
    private fun levels(rect: ChunkRect, ring: Int): List<Triple<Int, Int, Int>> =
        (rect.minX - ring..rect.maxX + ring).flatMap { cx ->
            (rect.minZ - ring..rect.maxZ + ring).map { cz -> Triple(cx, cz, rect.heldLevel(cx, cz)) }
        }

    @Test
    fun `vanilla region ticket levels`() {
        regionTicketLevel(1, 0) shouldBe BLOCK_TICKING_LEVEL
        regionTicketLevel(1, 1) shouldBe FULL_CHUNK_LEVEL
        regionTicketLevel(2, 0) shouldBe ENTITY_TICKING_LEVEL
    }

    @Test
    fun `a job box over four chunks runs scheduled ticks in every chunk and ticks no entities`() {
        val rect = ChunkRect.ofBlocks(-20, 5, 30, 60)
        rect shouldBe ChunkRect(-2, 0, 1, 3)
        for ((_, _, level) in levels(rect, 0)) {
            (level <= BLOCK_TICKING_LEVEL) shouldBe true
            (level > ENTITY_TICKING_LEVEL) shouldBe true
        }
    }
}
