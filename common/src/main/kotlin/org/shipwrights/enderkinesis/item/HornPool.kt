package org.shipwrights.enderkinesis.item

import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import net.minecraft.nbt.Tag

/** One pooled effect. For an instant effect, [total] is a use count, not ticks. */
data class PoolEntry(val id: String, val amplifier: Int, val total: Int)

/** What the holder and each ally receive from one drink under Health to the Company. */
data class CompanyShares(val holder: List<PoolEntry>, val ally: List<PoolEntry>)

/** Pure pool maths for the Drinking Horn; no Minecraft registry access. */
data class HornPool(
    val entries: List<PoolEntry> = emptyList(),
    val drinks: Int = 0,
    val color: Int = 0,
    /** Per-drink composition of the latest fill. It survives an empty horn, for Perpetual Stew. */
    val mix: List<PoolEntry> = emptyList(),
) {

    val isEmpty: Boolean get() = drinks == 0

    /** What one drink gives now: each total divided by drinks left, rounded down. */
    fun perDrink(): List<PoolEntry> {
        if (drinks == 0) return emptyList()
        return entries.map { it.copy(total = it.total / drinks) }.filter { it.total > 0 }
    }

    /** Adds one potion. Same id and amplifier sum; the other amplifiers stay apart. */
    fun add(potion: List<PoolEntry>, potionColor: Int, capacity: Int = BASE_DRINKS): HornPool {
        require(drinks < capacity) { "horn is full" }
        val merged = merge(potion)
        val filled = HornPool(merged, drinks + 1, blend(color, drinks, potionColor))
        return filled.copy(mix = filled.perDrink())
    }

    private fun merge(incoming: List<PoolEntry>): List<PoolEntry> {
        val merged = entries.toMutableList()
        for (add in incoming) {
            val at = merged.indexOfFirst { it.id == add.id && it.amplifier == add.amplifier }
            if (at < 0) merged.add(add) else merged[at] = merged[at].copy(total = merged[at].total + add.total)
        }
        return merged
    }

    /** Perpetual Stew: puts one drink of the stored mix back. Null when there is no mix or no room. */
    fun refill(capacity: Int): HornPool? {
        if (mix.isEmpty() || drinks >= capacity) return null
        val merged = merge(mix)
        return copy(entries = merged, drinks = drinks + 1)
    }

    /** Takes one drink. The last drink empties the pool, so rounding leftovers are never lost. */
    fun drink(): Pair<List<PoolEntry>, HornPool> {
        check(drinks > 0) { "horn is empty" }
        val given = perDrink()
        if (drinks == 1) return given to HornPool(color = color, mix = mix)
        val left = entries.map { e -> e.copy(total = e.total - e.total / drinks) }.filter { it.total > 0 }
        return given to copy(entries = left, drinks = drinks - 1)
    }

    fun save(): CompoundTag = CompoundTag().apply {
        putInt(NBT_DRINKS, drinks)
        putInt(NBT_COLOR, color)
        put(NBT_EFFECTS, entries.toTag())
        put(NBT_MIX, mix.toTag())
    }

    private fun List<PoolEntry>.toTag(): ListTag {
        val list = ListTag()
        for (e in this) {
            list.add(CompoundTag().apply {
                putString(NBT_ID, e.id)
                putInt(NBT_AMPLIFIER, e.amplifier)
                putInt(NBT_TOTAL, e.total)
            })
        }
        return list
    }

    companion object {
        const val BASE_DRINKS = 3
        const val MAX_DEEP_DRAUGHT = 2
        const val MAX_DRINKS = BASE_DRINKS + MAX_DEEP_DRAUGHT

        /** Perpetual Stew refills one drink about every 6000 ticks on average. */
        const val REFILL_MEAN_TICKS = 6000
        const val REFILL_CHANCE = 1.0 / REFILL_MEAN_TICKS

        const val NBT_ROOT = "DrinkingHorn"
        const val NBT_DRINKS = "Drinks"
        const val NBT_COLOR = "Color"
        const val NBT_EFFECTS = "Effects"
        const val NBT_MIX = "Mix"
        const val NBT_ID = "Id"
        const val NBT_AMPLIFIER = "Amp"
        const val NBT_TOTAL = "Total"

        fun capacity(deepDraughtLevel: Int): Int = BASE_DRINKS + deepDraughtLevel.coerceIn(0, MAX_DEEP_DRAUGHT)

        /** [roll] is a uniform value in [0, 1). */
        fun shouldRefill(roll: Double): Boolean = roll < REFILL_CHANCE

        /**
         * Health to the Company: splits each share evenly over [recipients] (holder plus allies).
         * The holder takes the remainder of every effect.
         */
        fun companyShares(share: List<PoolEntry>, recipients: Int): CompanyShares {
            require(recipients >= 1) { "needs the holder" }
            val ally = if (recipients == 1) emptyList() else share.map { it.copy(total = it.total / recipients) }.filter { it.total > 0 }
            val holder = share.map { it.copy(total = it.total - (recipients - 1) * (it.total / recipients)) }.filter { it.total > 0 }
            return CompanyShares(holder, ally)
        }

        /** Running average of potion colours, weighted by drinks held. Per channel. */
        fun blend(oldRgb: Int, oldDrinks: Int, newRgb: Int): Int {
            if (oldDrinks == 0) return newRgb and 0xFFFFFF
            var out = 0
            for (shift in intArrayOf(16, 8, 0)) {
                val avg = (((oldRgb shr shift) and 0xFF) * oldDrinks + ((newRgb shr shift) and 0xFF)) / (oldDrinks + 1)
                out = out or (avg shl shift)
            }
            return out
        }

        fun load(tag: CompoundTag?): HornPool {
            if (tag == null) return HornPool()
            val drinks = tag.getInt(NBT_DRINKS).coerceIn(0, MAX_DRINKS)
            val list = tag.getList(NBT_EFFECTS, Tag.TAG_COMPOUND.toInt())
            val mix = readEntries(tag.getList(NBT_MIX, Tag.TAG_COMPOUND.toInt()))
            val entries = if (drinks == 0) emptyList() else readEntries(list)
            return HornPool(entries, drinks, tag.getInt(NBT_COLOR), mix)
        }

        private fun readEntries(list: ListTag): List<PoolEntry> = (0 until list.size.coerceAtMost(MAX_ENTRIES)).map {
            val c = list.getCompound(it)
            PoolEntry(c.getString(NBT_ID), c.getInt(NBT_AMPLIFIER), c.getInt(NBT_TOTAL))
        }

        // Three potions of up to a handful of effects each; the cap bounds a corrupt tag.
        private const val MAX_ENTRIES = 64
    }
}
