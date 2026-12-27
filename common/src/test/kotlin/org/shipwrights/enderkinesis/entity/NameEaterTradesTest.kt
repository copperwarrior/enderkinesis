package org.shipwrights.enderkinesis.entity

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.kotest.matchers.shouldBe
import java.util.UUID
import net.minecraft.nbt.CompoundTag
import org.junit.jupiter.api.Test

class NameEaterTradesTest {

    private fun trade(name: String? = null, extra: String = "") =
        """{"cost":[{"item":"minecraft:emerald","count":2}],"result":{"item":"minecraft:name_tag"${name?.let { ",\"name\":\"$it\"" } ?: ""}$extra},"max_uses":1,"xp":5}"""

    private fun table(levels: String, restore: String = """[{"item":"minecraft:emerald","count":8}]"""): JsonObject =
        JsonParser.parseString("""{"restore_cost":$restore,"levels":$levels}""").asJsonObject

    private val twoLevels = """[{"xp":10,"trades":[${trade("A")},${trade("B")}]},{"trades":[${trade("C")},${trade()}]}]"""

    @Test
    fun `a good table parses with its names and costs`() {
        val t = parseNameEaterTrades(table(twoLevels))
        t.levels.size shouldBe 2
        t.levels[0].trades[0].variants.single().result.name shouldBe "A"
        t.levels[1].trades[1].variants.single().result.name shouldBe null
        t.restoreCostA.count shouldBe 8
        t.levels[0].trades[0].variants.single().costA.item.toString() shouldBe "minecraft:emerald"
    }

    @Test
    fun `restore book hands each name out once and survives a save`() {
        val owner = UUID.randomUUID()
        val book = NameRestoreBook()
        book.put(owner, "{\"text\":\"Bob\"}")
        val copy = NameRestoreBook().apply { load(book.save(CompoundTag())) }
        copy.take(owner) shouldBe "{\"text\":\"Bob\"}"
        copy.take(owner) shouldBe null
        copy.isEmpty() shouldBe true
        book.size shouldBe 1
    }
}
