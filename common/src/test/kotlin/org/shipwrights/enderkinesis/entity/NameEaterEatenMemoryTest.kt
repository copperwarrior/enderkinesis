package org.shipwrights.enderkinesis.entity

import io.kotest.matchers.shouldBe
import java.util.UUID
import org.junit.jupiter.api.Test

class NameEaterEatenMemoryTest {

    @Test
    fun `a name or a player once eaten is known, and survives a save`() {
        val steve = UUID.randomUUID()
        val m = NameEaterEatenMemory()
        m.add("Bob", null)
        m.add("Steve", steve)
        m.has("Bob", null) shouldBe true
        m.has("bob", null) shouldBe false
        m.has("Renamed", steve) shouldBe true
        m.has("Alice", UUID.randomUUID()) shouldBe false
        val copy = NameEaterEatenMemory().apply { load(m.save()) }
        copy.has("Bob", null) shouldBe true
        copy.has(null, steve) shouldBe true
    }
}
