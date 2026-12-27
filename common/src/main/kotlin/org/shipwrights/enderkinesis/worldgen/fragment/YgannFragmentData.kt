package org.shipwrights.enderkinesis.worldgen.fragment

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import net.minecraft.nbt.Tag
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.saveddata.SavedData
import org.shipwrights.enderkinesis.body.NO_SHIP
import java.util.UUID

enum class FragmentStage { QUEUED, LOADING, BUILDING, WELDING }

/** A slot whose every layer is used. */
const val SLOT_EXHAUSTED = Int.MIN_VALUE

const val NO_SPOT = Int.MIN_VALUE

const val NO_HOME = Long.MIN_VALUE

/** One fragment on its way from a quarry to a Ygann ship. */
class FragmentJob(val site: FragmentSite) {
    var stage = FragmentStage.QUEUED
    var sourceDim: String? = null
    var quarryIndex = -1
    var slot = -1
    var spotX = 0
    var spotY = NO_SPOT
    var spotZ = 0
    var headroom = 0
    var shipId = NO_SHIP
    var baseX = 0
    var baseY = 0
    var baseZ = 0
    var concretionIds = LongArray(0)
    var tries = 0

    /** Shipyard cell, as a long, where a village member's Name Eater spawns; [NO_HOME] for none. */
    var homeCell = NO_HOME

    /** The body unit of the fragment's cluster. */
    var unitKey = fragmentUnitKey(site.seed)

    // Session state, not saved: a restart takes the job back through LOADING and harvests the same spot again.
    var ticketsHeld = false
    var waitTicks = 0
    var cut: FragmentCut? = null
    var harvest: HarvestedFragment? = null
    var sectionsDone = 0
    var sectionCell = 0

    /** Shipyard chunks (as longs) this job tickets for its fill; held until the job ends, so its house stays loaded. */
    var targetTickets: LongArray? = null

    /** Players sent VS2's stop-chunk-updates for this fill; each gets the restart after the whole-chunk send. */
    val stalledPlayers = HashSet<UUID>()
    var slotChunksKnown = false
    var slotChunkX = 0
    var slotChunkZ = 0

    val slotKey: Long get() = slotKeyOf(quarryIndex, slot)

    fun save(): CompoundTag = CompoundTag().apply {
        put("Site", site.save())
        putString("Stage", stage.name)
        sourceDim?.let { putString("Source", it) }
        putInt("Quarry", quarryIndex)
        putInt("Slot", slot)
        putInt("SpotX", spotX)
        putInt("SpotY", spotY)
        putInt("SpotZ", spotZ)
        putInt("Headroom", headroom)
        putLong("Ship", shipId)
        putInt("BaseX", baseX)
        putInt("BaseY", baseY)
        putInt("BaseZ", baseZ)
        putLongArray("Concretions", concretionIds)
        putInt("Tries", tries)
        putLong("Home", homeCell)
        putString("Unit", unitKey)
    }

    companion object {
        fun load(tag: CompoundTag): FragmentJob = FragmentJob(FragmentSite.load(tag.getCompound("Site"))).apply {
            stage = FragmentStage.entries.firstOrNull { it.name == tag.getString("Stage") } ?: FragmentStage.QUEUED
            sourceDim = if (tag.contains("Source")) tag.getString("Source") else null
            quarryIndex = tag.getInt("Quarry")
            slot = tag.getInt("Slot")
            spotX = tag.getInt("SpotX")
            spotY = tag.getInt("SpotY")
            spotZ = tag.getInt("SpotZ")
            headroom = tag.getInt("Headroom")
            shipId = tag.getLong("Ship")
            baseX = tag.getInt("BaseX")
            baseY = tag.getInt("BaseY")
            baseZ = tag.getInt("BaseZ")
            concretionIds = tag.getLongArray("Concretions")
            tries = tag.getInt("Tries")
            homeCell = if (tag.contains("Home")) tag.getLong("Home") else NO_HOME
            unitKey = tag.getString("Unit")
        }
    }
}

fun slotKeyOf(quarryIndex: Int, slot: Int): Long = (quarryIndex.toLong() shl 8) or slot.toLong()

/** Ygann's record of fragment starts seen, jobs in progress, and the used quarry slots of each source dimension. */
class YgannFragmentData : SavedData() {
    /** A start chunk that generates again after a crash must not give its fragments twice. */
    val startsSeen = LongOpenHashSet()

    val jobs: MutableList<FragmentJob> = ArrayList()

    /** Cluster chains that wait for both of their fragments. */
    val pairs: MutableList<FragmentPair> = ArrayList()

    /** Welded fragment ship id → its cluster's unit key. Units are runtime state, so each load joins them again. */
    val unitShips = Long2ObjectOpenHashMap<String>()

    /** Name Eater villages by id. */
    val villages = Long2ObjectOpenHashMap<VillageRecord>()

    /** Source dimension id → slot key → the lowest Y used so far, or [SLOT_EXHAUSTED]. A missing slot is unused. */
    val slots = HashMap<String, Long2IntOpenHashMap>()

    fun slotsOf(dimension: String): Long2IntOpenHashMap = slots.getOrPut(dimension) {
        Long2IntOpenHashMap().apply { defaultReturnValue(Int.MAX_VALUE) }
    }

    /** Ship [shipId] is deleted. */
    fun forgetShip(shipId: Long) {
        if (unitShips.remove(shipId) == null) return
        for (village in villages.values) village.forgetShip(shipId)
        setDirty()
    }

    override fun save(tag: CompoundTag): CompoundTag {
        tag.putLongArray(STARTS, startsSeen.toLongArray())
        tag.put(JOBS, ListTag().apply { for (job in jobs) add(job.save()) })
        tag.put(PAIRS, ListTag().apply { for (pair in pairs) add(pair.save()) })
        tag.put(UNIT_SHIPS, ListTag().apply {
            for (entry in unitShips.long2ObjectEntrySet()) {
                add(CompoundTag().apply {
                    putLong("Ship", entry.longKey)
                    putString("Unit", entry.value)
                })
            }
        })
        tag.put(VILLAGES, ListTag().apply { for (v in villages.values) add(v.save()) })
        tag.put(SLOTS, CompoundTag().apply {
            for ((dimension, used) in slots) {
                val keys = used.keys.toLongArray()
                put(dimension, CompoundTag().apply {
                    putLongArray("Keys", keys)
                    putIntArray("Lows", IntArray(keys.size) { used.get(keys[it]) })
                })
            }
        })
        return tag
    }

    companion object {
        private const val KEY = "enderkinesis_ygann_fragments"
        private const val STARTS = "Starts"
        private const val JOBS = "Jobs"
        private const val SLOTS = "Slots"
        private const val PAIRS = "Pairs"
        private const val UNIT_SHIPS = "UnitShips"
        private const val VILLAGES = "Villages"

        fun get(level: ServerLevel): YgannFragmentData = level.dataStorage.computeIfAbsent(::load, ::YgannFragmentData, KEY)

        private fun load(tag: CompoundTag): YgannFragmentData {
            val out = YgannFragmentData()
            for (start in tag.getLongArray(STARTS)) out.startsSeen.add(start)
            for (node in tag.getList(JOBS, Tag.TAG_COMPOUND.toInt())) out.jobs.add(FragmentJob.load(node as CompoundTag))
            for (node in tag.getList(PAIRS, Tag.TAG_COMPOUND.toInt())) out.pairs.add(FragmentPair.load(node as CompoundTag))
            for (node in tag.getList(UNIT_SHIPS, Tag.TAG_COMPOUND.toInt())) {
                val entry = node as CompoundTag
                out.unitShips.put(entry.getLong("Ship"), entry.getString("Unit"))
            }
            for (node in tag.getList(VILLAGES, Tag.TAG_COMPOUND.toInt())) {
                val village = VillageRecord.load(node as CompoundTag)
                out.villages.put(village.id, village)
            }
            val slots = tag.getCompound(SLOTS)
            for (dimension in slots.allKeys) {
                val entry = slots.getCompound(dimension)
                val keys = entry.getLongArray("Keys")
                val lows = entry.getIntArray("Lows")
                val used = out.slotsOf(dimension)
                for (i in 0 until minOf(keys.size, lows.size)) used.put(keys[i], lows[i])
            }
            return out
        }
    }
}
