package org.shipwrights.enderkinesis.entity

import io.kotest.matchers.shouldBe
import java.util.UUID
import net.minecraft.nbt.CompoundTag
import org.junit.jupiter.api.Test

class EatenPlayerNamesTest {

    private val bob = UUID.randomUUID()
    private val ann = UUID.randomUUID()
    private val eaterA = UUID.randomUUID()
    private val bobJson = "{\"text\":\"Bob\"}"

    @Test
    fun `eaten names, holders and lines survive a save, names with no eater do not`() {
        val book = EatenNameBook()
        book.record(bob, "one")
        book.record(bob, "two")
        book.record(ann, "free")
        book.eat(bob, eaterA, bobJson)
        val copy = EatenNameBook().apply { load(book.save(CompoundTag())) }
        copy.eatenPlayers shouldBe setOf(bob)
        copy.entry(bob)?.holder shouldBe eaterA
        copy.entry(bob)?.nameJson shouldBe bobJson
        copy.lines(bob) shouldBe listOf("one", "two")
        copy.lines(ann) shouldBe emptyList()
    }
}
