package org.shipwrights.enderkinesis.block

import it.unimi.dsi.fastutil.longs.Long2LongLinkedOpenHashMap
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.StringTag
import net.minecraft.nbt.Tag
import net.minecraft.nbt.visitors.CollectFields
import net.minecraft.nbt.visitors.FieldSelector
import net.minecraft.server.level.ChunkLevel
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.chunk.ChunkStatus
import net.minecraft.world.level.chunk.storage.ChunkScanAccess
import org.shipwrights.enderkinesis.mixin.ChunkMapGetChunksAccessor
import kotlin.math.max

/** A status rank is [ChunkStatus.getIndex]; this value means the stored status is not read yet. */
const val UNKNOWN_RANK = -1

private const val RANK_BITS = 5
private const val RANK_MASK = (1L shl RANK_BITS) - 1
private const val STATUS_TAG = "Status"
private const val CACHE_CAPACITY = 8192
private const val STORED_STATUS_TTL_TICKS = 6000L
private const val SCANS_PER_TICK = 8
private const val MAX_SCANS_IN_FLIGHT = 32
private const val MAX_PENDING_SCANS = 1024

enum class HoldGenVerdict { PASS, WAIT, FAIL }

/**
 * Status rank that a hold needs at each Chebyshev ring past its rect, from ring 0 to the last ring that is
 * not EMPTY. Past that ring a chunk only loads: vanilla never saves an EMPTY chunk.
 */
fun holdRequiredRanks(): IntArray {
    val lastRing = ChunkLevel.MAX_LEVEL - 1 - regionTicketLevel(HOLD_TICKET_RADIUS, 0)
    return IntArray(lastRing + 1) { ChunkLevel.generationStatus(regionTicketLevel(HOLD_TICKET_RADIUS, it)).index }
}

/** A hold must not raise a chunk past the status it has, or the hold generates it. */
fun chunkVerdict(required: Int, loaded: Int, stored: Int): HoldGenVerdict = when {
    max(loaded, stored) >= required -> HoldGenVerdict.PASS
    stored == UNKNOWN_RANK -> HoldGenVerdict.WAIT
    else -> HoldGenVerdict.FAIL
}

/** LRU of stored status ranks. A rank below [fullRank] can still rise, so it expires after [ttl] ticks. */
class ChunkStatusCache(private val capacity: Int, private val ttl: Long, private val fullRank: Int) {
    init {
        require(capacity > 0 && ttl > 0) { "capacity and ttl must be positive" }
        require(fullRank in 0..RANK_MASK) { "rank $fullRank does not fit" }
    }

    private val entries = Long2LongLinkedOpenHashMap().apply { defaultReturnValue(-1L) }

    val size: Int get() = entries.size

    fun get(pos: Long, now: Long): Int {
        val packed = entries.getAndMoveToLast(pos)
        if (packed < 0) return UNKNOWN_RANK
        val rank = (packed and RANK_MASK).toInt()
        if (rank < fullRank && now - (packed ushr RANK_BITS) > ttl) {
            entries.remove(pos)
            return UNKNOWN_RANK
        }
        return rank
    }

    fun put(pos: Long, rank: Int, now: Long) {
        require(rank in 0..RANK_MASK) { "rank $rank does not fit" }
        require(now >= 0) { "game time must not be negative" }
        entries.putAndMoveToLast(pos, (now shl RANK_BITS) or rank.toLong())
        while (entries.size > capacity) entries.removeFirstLong()
    }
}

/**
 * Lets a chunk hold start only when no chunk the hold reaches would generate. Server thread only; the stored
 * statuses come from the IO worker and are handed back through [net.minecraft.server.MinecraftServer.execute].
 */
class HoldGenGate(private val level: ServerLevel) {
    private val fullRank = ChunkStatus.FULL.index
    private val requiredRanks = holdRequiredRanks()
    private val cache = ChunkStatusCache(CACHE_CAPACITY, STORED_STATUS_TTL_TICKS, fullRank)
    private val pending = LongLinkedOpenHashSet()
    private val inFlight = LongOpenHashSet()

    /** WAIT queues reads of the unknown chunks; ask again later. */
    fun check(rect: ChunkRect): HoldGenVerdict {
        val now = level.gameTime
        val chunkMap = level.chunkSource.chunkMap as ChunkMapGetChunksAccessor
        val reach = requiredRanks.size - 1
        var verdict = HoldGenVerdict.PASS
        for (cx in rect.minX - reach..rect.maxX + reach) for (cz in rect.minZ - reach..rect.maxZ + reach) {
            val required = requiredRanks[rect.ring(cx, cz)]
            val pos = ChunkPos.asLong(cx, cz)
            val stored = cache.get(pos, now)
            if (stored >= required) continue
            val loaded = chunkMap.`enderkinesis$getVisibleChunkIfPresent`(pos)?.lastAvailableStatus?.index ?: UNKNOWN_RANK
            if (loaded == fullRank) cache.put(pos, fullRank, now)
            when (chunkVerdict(required, loaded, stored)) {
                HoldGenVerdict.PASS -> Unit
                HoldGenVerdict.FAIL -> return HoldGenVerdict.FAIL
                HoldGenVerdict.WAIT -> {
                    verdict = HoldGenVerdict.WAIT
                    if (pending.size < MAX_PENDING_SCANS && !inFlight.contains(pos)) pending.add(pos)
                }
            }
        }
        return verdict
    }

    fun tick() {
        if (pending.isEmpty()) return
        val scanner = level.chunkSource.chunkScanner()
        var issued = 0
        while (issued < SCANS_PER_TICK && inFlight.size < MAX_SCANS_IN_FLIGHT && !pending.isEmpty()) {
            val pos = pending.removeFirstLong()
            if (!inFlight.add(pos)) continue
            issued++
            scan(scanner, pos)
        }
    }

    private fun scan(scanner: ChunkScanAccess, pos: Long) {
        val fields = CollectFields(FieldSelector(StringTag.TYPE, STATUS_TAG))
        val server = level.server
        scanner.scanChunk(ChunkPos(pos), fields).whenComplete { _, error ->
            val rank = if (error == null) storedRank(fields.result) else UNKNOWN_RANK
            server.execute { onScanned(pos, rank) }
        }
    }

    private fun onScanned(pos: Long, rank: Int) {
        inFlight.remove(pos)
        if (rank != UNKNOWN_RANK) cache.put(pos, rank, level.gameTime)
    }
}

// A chunk that is not on disk gives no tag; vanilla then starts it at EMPTY.
private fun storedRank(tag: Tag?): Int {
    val root = tag as? CompoundTag
    if (root == null || !root.contains(STATUS_TAG, Tag.TAG_STRING.toInt())) return ChunkStatus.EMPTY.index
    return ChunkStatus.byName(root.getString(STATUS_TAG)).index
}
