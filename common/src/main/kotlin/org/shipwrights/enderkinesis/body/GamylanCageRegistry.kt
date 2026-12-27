package org.shipwrights.enderkinesis.body

import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import java.util.concurrent.ConcurrentHashMap
import net.minecraft.resources.ResourceKey
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.Level

/**
 * Server-side per-dimension registry of the LIVE Wand-of-Ga'Mylan cages keyed by
 * their VS body ID. A stored cage is in no registry. Live cache; [GamylanCagePersistence] is the on-disk
 * source of truth. Mutations that need to survive a restart go through
 * [add] / [remove] (which mark the SavedData dirty) — record fields
 * that mutate in place (hp, fadeComplete, lastDamageTick, droppedItems)
 * are dirtied by the caller after the write via
 * [GamylanCagePersistence.markDirty].
 *
 * Thread-safety: server tick is single-threaded but VS2 phys-tick fires
 * off-thread, and the renderer may snapshot the registry from a worker
 * if any future code paths read concurrently. The [ConcurrentHashMap]
 * keeps single-key writes safe; callers that need consistent multi-key
 * snapshots use [snapshot].
 */
object GamylanCageRegistry {

    private val byDimension: ConcurrentHashMap<ResourceKey<Level>, ConcurrentHashMap<Long, GamylanCageData>> =
        ConcurrentHashMap()

    // The physics thread asks for every collision event: no Long boxing. Rebuilt whole on each change, read lock-free.
    @Volatile
    private var idsByVsDim: Map<String, LongOpenHashSet> = emptyMap()

    @Synchronized
    private fun publishIds() {
        val out = HashMap<String, LongOpenHashSet>()
        for (map in byDimension.values) {
            for ((id, data) in map) out.getOrPut(data.dimId) { LongOpenHashSet() }.add(id)
        }
        idsByVsDim = out
    }

    fun add(level: ServerLevel, data: GamylanCageData) {
        byDimension.computeIfAbsent(level.dimension()) { ConcurrentHashMap() }[data.bodyId] = data
        publishIds()
        val store = GamylanCagePersistence.forLevel(level)
        store.records[data.key] = data
        store.setDirty()
        level.bodyUnits.join(gamylanUnitKey(data.key), data.bodyId, GamylanCageCodec)
    }

    fun remove(level: ServerLevel, bodyId: Long): GamylanCageData? {
        val removed = byDimension[level.dimension()]?.remove(bodyId)
        if (removed != null) {
            publishIds()
            val store = GamylanCagePersistence.forLevel(level)
            store.records.remove(removed.key)
            store.setDirty()
            level.bodyUnits.leave(bodyId)
        }
        return removed
    }

    /** Hydration path called from SERVER_LEVEL_LOAD. Populates the
     *  in-memory cache from the SavedData without re-dirtying the
     *  store — the records were just read from disk. */
    fun restore(level: ServerLevel, data: GamylanCageData) {
        byDimension.computeIfAbsent(level.dimension()) { ConcurrentHashMap() }[data.bodyId] = data
        publishIds()
        level.bodyUnits.join(gamylanUnitKey(data.key), data.bodyId, GamylanCageCodec)
    }

    fun get(level: ServerLevel, bodyId: Long): GamylanCageData? {
        return byDimension[level.dimension()]?.get(bodyId)
    }

    /** Snapshot of every cage in [level] for a full-list sync. */
    fun snapshot(level: ServerLevel): List<GamylanCageData> {
        val perDim = byDimension[level.dimension()] ?: return emptyList()
        return ArrayList(perDim.values)
    }

    /** True when no dimension has a cage. For the per-move fast exit; any thread. */
    fun hasNone(): Boolean {
        for (cages in byDimension.values) if (cages.isNotEmpty()) return false
        return true
    }

    /** Off-thread safe: the VS2 physics thread calls it and holds no MC locks. */
    fun isCageIn(vsDimId: String, bodyId: Long): Boolean = idsByVsDim[vsDimId]?.contains(bodyId) == true

    /** Off-thread safe: the VS2 physics thread calls it and holds no MC locks. */
    fun forEachInVsDim(vsDimId: String, action: (GamylanCageData) -> Unit) {
        for (map in byDimension.values) {
            for (data in map.values) {
                if (data.dimId == vsDimId) action(data)
            }
        }
    }

    /** In singleplayer the JVM lives across worlds, and VS2 ids start again in each save. */
    fun clearSession() {
        byDimension.clear()
        publishIds()
    }
}
