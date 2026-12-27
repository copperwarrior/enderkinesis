package org.shipwrights.enderkinesis.block

import io.kotest.matchers.shouldBe
import net.minecraft.SharedConstants
import net.minecraft.server.Bootstrap
import net.minecraft.server.level.ChunkLevel
import net.minecraft.world.level.chunk.ChunkStatus
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class WohlonHoldGenGateTest {

    @BeforeAll
    fun bootstrap() {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
    }

    @Test
    fun `a hold needs vanilla's status ladder out to ring 12`() {
        val ladder = listOf(ChunkStatus.FULL, ChunkStatus.FULL, ChunkStatus.INITIALIZE_LIGHT, ChunkStatus.CARVERS, ChunkStatus.BIOMES) +
            List(8) { ChunkStatus.STRUCTURE_STARTS }
        holdRequiredRanks().toList() shouldBe ladder.map { it.index }
        ChunkLevel.generationStatus(regionTicketLevel(HOLD_TICKET_RADIUS, ladder.size)) shouldBe ChunkStatus.EMPTY
        ChunkLevel.isLoaded(regionTicketLevel(HOLD_TICKET_RADIUS, ladder.size)) shouldBe true
        ChunkLevel.isLoaded(regionTicketLevel(HOLD_TICKET_RADIUS, ladder.size + 1)) shouldBe false
    }

    @Test
    fun `a chunk passes when the loaded or stored status reaches the need`() {
        chunkVerdict(required = 4, loaded = UNKNOWN_RANK, stored = 4) shouldBe HoldGenVerdict.PASS
        chunkVerdict(required = 4, loaded = 6, stored = UNKNOWN_RANK) shouldBe HoldGenVerdict.PASS
        chunkVerdict(required = 4, loaded = 2, stored = UNKNOWN_RANK) shouldBe HoldGenVerdict.WAIT
        chunkVerdict(required = 4, loaded = UNKNOWN_RANK, stored = 3) shouldBe HoldGenVerdict.FAIL
        chunkVerdict(required = 1, loaded = UNKNOWN_RANK, stored = 0) shouldBe HoldGenVerdict.FAIL
    }
}
