package org.shipwrights.enderkinesis.ritual

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.kotest.matchers.shouldBe
import java.io.File
import net.minecraft.SharedConstants
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.NbtIo
import net.minecraft.nbt.Tag
import net.minecraft.server.Bootstrap
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CapturingLayoutTest {

    /** A template block as the matcher sees it: block id and candle count ("" for none). */
    private data class Cell(val block: String, val candles: String)

    private class Template(val center: Cell, val cells: Map<Pair<Int, Int>, Cell>)

    @BeforeAll
    fun bootstrap() {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
    }

    private fun readTemplate(name: String, isCenter: (Cell) -> Boolean): Template {
        val stream = requireNotNull(javaClass.getResourceAsStream("/data/enderkinesis/structures/rituals/$name.nbt")) { "missing $name" }
        val tag = stream.use(NbtIo::readCompressed)
        val palette = tag.getList("palette", Tag.TAG_COMPOUND.toInt()).map {
            val entry = it as CompoundTag
            Cell(entry.getString("Name"), entry.getCompound("Properties").getString("candles"))
        }
        val placed = tag.getList("blocks", Tag.TAG_COMPOUND.toInt()).map {
            val block = it as CompoundTag
            val pos = block.getList("pos", Tag.TAG_INT.toInt())
            Triple(pos.getInt(0), pos.getInt(2), palette[block.getInt("state")])
        }
        val centers = placed.filter { isCenter(it.third) }
        centers.size shouldBe 1
        val (cx, cz, center) = centers.single()
        return Template(center, placed.filter { it !== centers.single() }.associate { (x, z, cell) -> (x - cx to z - cz) to cell })
    }

    private fun capture() = readTemplate("capturing") { it.block == "enderkinesis:heart_candle" }

    @Test
    fun `the json names the template, the projectile ship trigger and the effect`() {
        val json = ritualJson("capturing")
        json.get("layout").asString shouldBe "enderkinesis:rituals/capturing"
        json.getAsJsonObject("center").get("block").asString shouldBe "enderkinesis:heart_candle"
        val trigger = json.getAsJsonObject("trigger")
        trigger.get("type").asString shouldBe "enderkinesis:projectile_at_ship"
        trigger.get("radius").asDouble shouldBe 5.0
        trigger.get("range").asDouble shouldBe 512.0
        trigger.get("height").asDouble shouldBe 512.0
        json.getAsJsonObject("effect").get("type").asString shouldBe "enderkinesis:capturing"
    }

    @Test
    fun `no other rite with the same centre fires inside a Twin Ring, nor the Twin Ring inside another`() {
        val ring = capture()
        val dir = File(requireNotNull(javaClass.getResource("/data/enderkinesis/rituals")).toURI())
        for (file in requireNotNull(dir.listFiles()).filter { it.extension == "json" && it.nameWithoutExtension != "capturing" }) {
            val json = JsonParser.parseString(file.readText()).asJsonObject
            val centerJson = json.getAsJsonObject("center")
            val centerBlock = centerJson.get("block").asString
            if (centerBlock != ring.center.block) continue
            val layout = json.get("layout").asString.substringAfter("rituals/")
            val other = readTemplate(layout) { it.block == centerBlock }
            for (turn in 0 until 4) {
                val turned = other.cells.mapKeys { (offset, _) -> rotate(offset, turn) }
                turned.all { (offset, cell) -> ring.cells[offset] == cell } shouldBe false
                ring.cells.all { (offset, cell) -> turned[offset] == cell } shouldBe false
            }
        }
    }

    private fun ritualJson(name: String): JsonObject {
        val stream = requireNotNull(javaClass.getResourceAsStream("/data/enderkinesis/rituals/$name.json")) { "missing $name" }
        return stream.use { JsonParser.parseString(it.readBytes().decodeToString()).asJsonObject }
    }

    private fun rotate(offset: Pair<Int, Int>, turns: Int): Pair<Int, Int> {
        var (x, z) = offset
        repeat(turns) { val t = x; x = -z; z = t }
        return x to z
    }
}
