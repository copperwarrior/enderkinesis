package org.shipwrights.enderkinesis.entity

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.mojang.logging.LogUtils
import java.util.UUID
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.Style
import net.minecraft.network.chat.TextColor
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.packs.resources.ResourceManager
import net.minecraft.server.packs.resources.SimpleJsonResourceReloadListener
import net.minecraft.util.profiling.ProfilerFiller
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.item.trading.MerchantOffer
import org.shipwrights.enderkinesis.EnderkinesisMod
import org.shipwrights.enderkinesis.text.NAME_FX_RAINBOW
import org.shipwrights.enderkinesis.text.NAME_FX_WAVY
import org.shipwrights.enderkinesis.text.nameFxComponent
import org.shipwrights.enderkinesis.text.nameFxInsertion

/** One cost or result stack of a trade, by item id. */
class NameEaterStackDef(val item: ResourceLocation, val count: Int)

/** The look of a unique name: vanilla style flags, a colour, a font, and the animated name-fx flags ([NAME_FX_RAINBOW], [NAME_FX_WAVY]). */
class NameEaterNameStyle(
    val color: String? = null, val font: ResourceLocation? = null,
    val bold: Boolean = false, val italic: Boolean = false, val strikethrough: Boolean = false,
    val underlined: Boolean = false, val obfuscated: Boolean = false, val fx: Int = 0,
)

/** A trade result: a stack, and an optional unique name with its look. */
class NameEaterResultDef(val stack: NameEaterStackDef, val name: String?, val style: NameEaterNameStyle)

/** Friendly font names of the trade JSON; a full id of one of these fonts works too. */
internal val NAME_EATER_FONTS: Map<String, ResourceLocation> = mapOf(
    "sga" to ResourceLocation("minecraft", "alt"),
    "illageralt" to ResourceLocation("minecraft", "illageralt"),
    // The Sselith books' font (TomeLore.SERIF_STYLE).
    "sselith" to ResourceLocation(EnderkinesisMod.MOD_ID, "serif"),
    "sloppy" to ResourceLocation(EnderkinesisMod.MOD_ID, "sloppy"),
)

private fun parseFont(value: String, where: String): ResourceLocation {
    NAME_EATER_FONTS[value]?.let { return it }
    val id = ResourceLocation.tryParse(value)
    require(id != null && id in NAME_EATER_FONTS.values) { "$where has an unknown font: $value (use ${NAME_EATER_FONTS.keys})" }
    return id
}

class NameEaterTradeDef(
    val costA: NameEaterStackDef, val costB: NameEaterStackDef?, val result: NameEaterResultDef,
    val maxUses: Int, val xp: Int,
)

/** One pool entry: a plain trade, or a `variants` group that rolls one of its trades, so the group has one trade's odds. */
class NameEaterPoolEntry(val variants: List<NameEaterTradeDef>)

/**
 * One merchant level: its pool of [trades], of which it offers [minOffers]..[maxOffers] at random, and the total
 * trade XP that reaches the next level (null on the last).
 */
class NameEaterLevelDef(val xpToNext: Int?, val trades: List<NameEaterPoolEntry>, val minOffers: Int, val maxOffers: Int) {
    /** Trades of distinct pool entries for one roll; [nextInt] gives 0 until its bound. */
    fun pick(nextInt: (Int) -> Int): List<NameEaterTradeDef> {
        val pool = trades.toMutableList()
        val count = minOffers + nextInt(maxOffers - minOffers + 1)
        return List(count) { pool.removeAt(nextInt(pool.size)).variants.let { it[nextInt(it.size)] } }
    }
}

/** The Name Eater's trade table: the price of an eaten name back, and its levels from 1 up. */
class NameEaterTradeTable(
    val restoreCostA: NameEaterStackDef, val restoreCostB: NameEaterStackDef?, val levels: List<NameEaterLevelDef>,
) {
    /** The merchant level (1-based) at total trade XP [xp]. */
    fun levelForXp(xp: Int): Int {
        var level = 1
        for (i in 0 until levels.size - 1) {
            val next = levels[i].xpToNext ?: break
            if (xp < next) break
            level = i + 2
        }
        return level
    }
}

/** Parses and checks one `name_eater_trades` JSON; throws [IllegalArgumentException] naming the fault. */
fun parseNameEaterTrades(json: JsonObject): NameEaterTradeTable {
    val restore = requireNotNull(json.getAsJsonArray("restore_cost")) { "needs \"restore_cost\"" }
    require(restore.size() in 1..2) { "\"restore_cost\" holds 1 or 2 stacks" }
    val levelsJson = requireNotNull(json.getAsJsonArray("levels")) { "needs \"levels\"" }
    require(levelsJson.size() >= 1) { "needs at least one level" }
    val levels = levelsJson.mapIndexed { i, element ->
        val level = element.asJsonObject
        val trades = requireNotNull(level.getAsJsonArray("trades")) { "level ${i + 1} needs \"trades\"" }
        val minOffers = level.get("min_offers")?.asInt ?: 1
        val maxOffers = level.get("max_offers")?.asInt ?: minOffers
        require(minOffers >= 1 && maxOffers >= minOffers && maxOffers <= trades.size()) {
            "level ${i + 1} needs 1 <= \"min_offers\" <= \"max_offers\" <= its ${trades.size()} trades"
        }
        val xp = if (level.has("xp")) level.get("xp").asInt else null
        require(i == levelsJson.size() - 1 || xp != null) { "level ${i + 1} needs \"xp\" to reach the next level" }
        NameEaterLevelDef(
            xp, trades.mapIndexed { t, entry -> parseEntry(entry.asJsonObject, "level ${i + 1} trade ${t + 1}") }, minOffers, maxOffers,
        )
    }
    var last = 0
    for ((i, level) in levels.withIndex()) {
        val xp = level.xpToNext ?: continue
        require(xp > last) { "level ${i + 1} \"xp\" must be above the level before" }
        last = xp
    }
    return NameEaterTradeTable(
        parseStack(restore[0].asJsonObject, "restore_cost"),
        if (restore.size() > 1) parseStack(restore[1].asJsonObject, "restore_cost") else null,
        levels,
    )
}

private fun parseEntry(json: JsonObject, where: String): NameEaterPoolEntry {
    val variants = json.getAsJsonArray("variants") ?: return NameEaterPoolEntry(listOf(parseTrade(json, where)))
    require(variants.size() >= 1) { "$where \"variants\" needs at least one trade" }
    return NameEaterPoolEntry(variants.mapIndexed { v, trade -> parseTrade(trade.asJsonObject, "$where variant ${v + 1}") })
}

private fun parseTrade(json: JsonObject, where: String): NameEaterTradeDef {
    val cost = requireNotNull(json.getAsJsonArray("cost")) { "$where needs \"cost\"" }
    require(cost.size() in 1..2) { "$where \"cost\" holds 1 or 2 stacks" }
    val result = requireNotNull(json.getAsJsonObject("result")) { "$where needs \"result\"" }
    val maxUses = json.get("max_uses")?.asInt ?: DEFAULT_MAX_USES
    val xp = json.get("xp")?.asInt ?: 0
    require(maxUses >= 1) { "$where \"max_uses\" must be at least 1" }
    require(xp >= 0) { "$where \"xp\" must not be negative" }
    return NameEaterTradeDef(
        parseStack(cost[0].asJsonObject, where),
        if (cost.size() > 1) parseStack(cost[1].asJsonObject, where) else null,
        NameEaterResultDef(
            parseStack(result, where),
            result.get("name")?.asString?.also { require(it.isNotBlank()) { "$where has a blank name" } },
            parseNameStyle(result, where),
        ),
        maxUses, xp,
    )
}

private fun parseNameStyle(json: JsonObject, where: String): NameEaterNameStyle {
    fun flag(key: String) = json.get(key)?.asBoolean ?: false
    val color = json.get("color")?.asString
    require(color == null || TextColor.parseColor(color) != null) { "$where has an unknown colour: $color" }
    var fx = 0
    if (flag("rainbow")) fx = fx or NAME_FX_RAINBOW
    if (flag("wavy")) fx = fx or NAME_FX_WAVY
    return NameEaterNameStyle(
        color, json.get("font")?.asString?.let { parseFont(it, where) },
        flag("bold"), flag("italic"), flag("strikethrough"), flag("underlined"), flag("obfuscated"), fx,
    )
}

/** [this] with every part of [look] applied. */
internal fun Style.with(look: NameEaterNameStyle): Style {
    var s = withBold(look.bold).withItalic(look.italic).withStrikethrough(look.strikethrough)
        .withUnderlined(look.underlined).withObfuscated(look.obfuscated)
    look.color?.let { s = s.withColor(TextColor.parseColor(it)) }
    look.font?.let { s = s.withFont(it) }
    nameFxInsertion(look.fx)?.let { s = s.withInsertion(it) }
    return s
}

private fun parseStack(json: JsonObject, where: String): NameEaterStackDef {
    val id = requireNotNull(json.get("item")?.asString) { "$where: a stack needs \"item\"" }
    val count = json.get("count")?.asInt ?: 1
    require(count in 1..MAX_STACK) { "$where: count must be 1..$MAX_STACK" }
    return NameEaterStackDef(requireNotNull(ResourceLocation.tryParse(id)) { "$where: bad item id $id" }, count)
}

private const val DEFAULT_MAX_USES = 4

private const val DAY_TICKS = 24_000L
// Villager.MIN_RESTOCK_GAP_TICKS / MAX_RESTOCKS_PER_DAY, and the WORK span of the vanilla villager schedule.
private const val RESTOCK_GAP_TICKS = 2_400L
const val NAME_EATER_MAX_RESTOCKS_PER_DAY = 2
private const val WORK_START = 2_000L
private const val WORK_END = 9_000L

/** The day number of [dayTime], which starts a new restock count. */
fun nameEaterRestockDay(dayTime: Long): Long = Math.floorDiv(dayTime, DAY_TICKS)

/** True when used plain offers may refill: in work hours, [RESTOCK_GAP_TICKS] after the last refill, under the daily cap. */
fun nameEaterMayRestock(dayTime: Long, gameTime: Long, lastRestock: Long, restocksToday: Int, anyUsed: Boolean): Boolean =
    anyUsed && restocksToday < NAME_EATER_MAX_RESTOCKS_PER_DAY && gameTime - lastRestock >= RESTOCK_GAP_TICKS &&
        Math.floorMod(dayTime, DAY_TICKS) in WORK_START until WORK_END
private const val MAX_STACK = 64

/** Loads `data/<ns>/name_eater_trades/name_eater.json`; a pack replaces it by the same path. */
object NameEaterTrades : SimpleJsonResourceReloadListener(Gson(), "name_eater_trades") {
    private val LOG = LogUtils.getLogger()
    private val TABLE_ID = EnderkinesisMod.id("name_eater")

    @Volatile
    var table: NameEaterTradeTable? = null
        private set

    override fun apply(objects: MutableMap<ResourceLocation, JsonElement>, manager: ResourceManager, profiler: ProfilerFiller) {
        val json = objects[TABLE_ID] as? JsonObject
        table = if (json == null) {
            LOG.warn("Name Eater trades: no {} table", TABLE_ID)
            null
        } else {
            runCatching { parseNameEaterTrades(json) }.onFailure { LOG.warn("Name Eater trades not loaded: {}", it.message) }.getOrNull()
        }
    }
}

/** The vanilla offer of [def]; null when an item id is not registered. */
internal fun NameEaterTradeDef.toOffer(): MerchantOffer? {
    val a = costA.toStack() ?: return null
    val b = costB?.let { it.toStack() ?: return null } ?: ItemStack.EMPTY
    val out = result.stack.toStack() ?: return null
    result.name?.let { name -> out.setHoverName(nameFxComponent(name, Style.EMPTY.with(result.style))) }
    return MerchantOffer(a, b, out, maxUses, xp, PRICE_MULTIPLIER)
}

/** A restore offer: a name tag bearing [eaten], the name of [owner], bought back for the table's restore cost. */
internal fun NameEaterTradeTable.restoreOffer(eaten: Component, owner: UUID): MerchantOffer? {
    val a = restoreCostA.toStack() ?: return null
    val b = restoreCostB?.let { it.toStack() ?: return null } ?: ItemStack.EMPTY
    val tag = ItemStack(Items.NAME_TAG)
    tag.setHoverName(eaten.copy())
    tag.orCreateTag.putBoolean(RESTORE_TAG, true)
    tag.orCreateTag.putUUID(RESTORE_OWNER_TAG, owner)
    return MerchantOffer(a, b, tag, 1, 0, PRICE_MULTIPLIER)
}

fun MerchantOffer.isNameRestore(): Boolean = result.tag?.getBoolean(RESTORE_TAG) == true

/** The owner of the name that this restore offer gives back; null on other offers. */
internal fun MerchantOffer.restoreOwner(): UUID? = result.tag?.takeIf { isNameRestore() && it.hasUUID(RESTORE_OWNER_TAG) }?.getUUID(RESTORE_OWNER_TAG)

private fun NameEaterStackDef.toStack(): ItemStack? {
    val item = BuiltInRegistries.ITEM.getOptional(item).orElse(null) ?: return null
    return ItemStack(item, count)
}

private const val RESTORE_TAG = "enderkinesis_name_restore"
private const val RESTORE_OWNER_TAG = "enderkinesis_name_owner"
private const val PRICE_MULTIPLIER = 0.05f
