package org.shipwrights.enderkinesis.spell

import dev.architectury.event.events.common.TickEvent
import it.unimi.dsi.fastutil.ints.IntArrayList
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongArrayList
import net.minecraft.core.BlockPos
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.util.Mth
import net.minecraft.world.level.ChunkPos
import java.util.WeakHashMap

/**
 * The server side of [GasFree]. Gas released in one 4-block bucket over [GATHER_TICKS] ticks becomes one parcel, so a
 * venting ship makes a few puffs, not one parcel for each cell. Clients get each new or changed parcel once.
 */
object GasFreeParcels {
    private const val GATHER_TICKS = 4L
    private const val GATHER_CELL = 4.0
    // BlockPos.asLong keeps 12 bits of y.
    private const val BUCKET_Y_LIMIT = 2048
    private const val RETRY_TICKS = 10
    private const val GATHER_POOL_CAP = 256
    /** Entries in one packet, at most: every parcel of every kind, and as many that are gone. */
    val MAX_ENTRIES = 2 * GasFree.CAP * GasKind.entries.size

    private val KINDS = GasKind.entries

    private class Gather {
        var mass = 0.0
        var x = 0.0; var y = 0.0; var z = 0.0
        var vx = 0.0; var vy = 0.0; var vz = 0.0
        var volume = 0.0

        fun clear() {
            mass = 0.0; x = 0.0; y = 0.0; z = 0.0; vx = 0.0; vy = 0.0; vz = 0.0; volume = 0.0
        }
    }

    private class LevelFree {
        val pools = Array(KINDS.size) { FreeParcels(GasJetParcels(GasFree.CAP)) }
        val gathers = Array(KINDS.size) { Long2ObjectOpenHashMap<Gather>() }
        // Parcels merged away this tick, for the clients.
        val goneIds = IntArrayList()
        val goneKinds = IntArrayList()
        val goneChunks = LongArrayList()
        var nextId = 0

        fun isEmpty(): Boolean = pools.all { it.p.n == 0 } && gathers.all { it.isEmpty() } && goneIds.isEmpty
    }

    // Server thread only.
    private val levels = WeakHashMap<ServerLevel, LevelFree>()
    private val gatherPool = ArrayList<Gather>()
    private val cell = BlockPos.MutableBlockPos()
    private val recipients = HashSet<ServerPlayer>()

    fun init() {
        TickEvent.SERVER_LEVEL_POST.register { level -> tick(level) }
    }

    /**
     * Takes [mass] of [kind] at the world point ([x], [y], [z]) with the world velocity ([vx], [vy], [vz]) in blocks a
     * tick. [volume] is the space the gas takes, in blocks. It becomes a free parcel at the next gather.
     */
    @Suppress("LongParameterList") // A point, a velocity and the gas.
    fun release(
        level: ServerLevel, kind: GasKind, x: Double, y: Double, z: Double, vx: Double, vy: Double, vz: Double,
        mass: Float, volume: Double,
    ) {
        require(mass.isFinite() && volume.isFinite()) { "mass $mass volume $volume" }
        if (mass <= GasFree.EPSILON) return
        val lf = levels.getOrPut(level) { LevelFree() }
        val by = Mth.floor(y / GATHER_CELL).coerceIn(-BUCKET_Y_LIMIT, BUCKET_Y_LIMIT - 1)
        val key = BlockPos.asLong(Mth.floor(x / GATHER_CELL), by, Mth.floor(z / GATHER_CELL))
        val map = lf.gathers[kind.ordinal]
        var g = map.get(key)
        if (g == null) {
            g = gatherPool.removeLastOrNull() ?: Gather()
            g.clear()
            map.put(key, g)
        }
        val m = mass.toDouble()
        g.mass += m
        g.x += x * m; g.y += y * m; g.z += z * m
        g.vx += vx * m; g.vy += vy * m; g.vz += vz * m
        g.volume += volume.coerceAtLeast(0.0)
    }

    /** Gives the gas inside the build height back to the grid before it freezes at server stop. Gas out of it is lost. */
    fun returnAll() {
        for ((level, lf) in levels) {
            for (k in KINDS.indices) {
                flush(level, lf, k)
                val p = lf.pools[k].p
                for (i in 0 until p.n) {
                    if (GasFree.outside(level, p.y[i])) continue
                    // Gas that finds no room within the spill walk of forceDeposit is lost; at most one parcel.
                    GasField.forceDeposit(level, cell.set(p.x[i], p.y[i], p.z[i]), p.held[i], KINDS[k])
                }
            }
        }
        levels.clear()
    }

    fun forEachParcel(level: ServerLevel, kind: GasKind, visitor: ParcelVisitor) {
        levels[level]?.let { GasJets.visitParcels(it.pools[kind.ordinal].p, visitor) }
    }

    fun anyParcels(level: ServerLevel, kind: GasKind): Boolean = (levels[level]?.pools?.get(kind.ordinal)?.p?.n ?: 0) > 0

    private fun tick(level: ServerLevel) {
        val lf = levels[level] ?: return
        for (k in KINDS.indices) step(level, lf.pools[k], KINDS[k])
        if (level.gameTime % GATHER_TICKS == 0L) for (k in KINDS.indices) flush(level, lf, k)
        send(level, lf)
        if (lf.isEmpty()) levels.remove(level)
    }

    private fun step(level: ServerLevel, pool: FreeParcels, kind: GasKind) {
        val p = pool.p
        var i = p.n - 1
        while (i >= 0) {
            // The client runs the same drift and ends a parcel at the same rules, so no end needs a packet.
            val keep = if (GasFree.outside(level, p.y[i])) GasFree.drift(kind, p, i) else settle(level, kind, pool, i)
            if (!keep) pool.removeAt(i)
            i--
        }
    }

    /** A parcel inside the build height gives its gas to the cells. False when all of it found room. */
    private fun settle(level: ServerLevel, kind: GasKind, pool: FreeParcels, i: Int): Boolean {
        val p = pool.p
        if (p.wait[i] > 0) {
            p.wait[i]--
            return true
        }
        if (!level.isLoaded(cell.set(p.x[i], p.y[i], p.z[i]))) {
            p.wait[i] = RETRY_TICKS
            return true
        }
        val left = GasJets.handOffFree(level, kind, p, i, p.held[i])
        if (left <= GasFree.EPSILON) return false
        p.held[i] = left
        p.vx[i] = 0.0; p.vy[i] = 0.0; p.vz[i] = 0.0
        p.wait[i] = RETRY_TICKS
        return true
    }

    private fun flush(level: ServerLevel, lf: LevelFree, k: Int) {
        val map = lf.gathers[k]
        if (map.isEmpty()) return
        val it = map.values.iterator()
        while (it.hasNext()) {
            val g = it.next()
            spawnGathered(level, lf, k, g)
            if (gatherPool.size < GATHER_POOL_CAP) gatherPool.add(g)
        }
        map.clear()
    }

    private fun spawnGathered(level: ServerLevel, lf: LevelFree, k: Int, g: Gather) {
        val m = g.mass
        if (m <= 0.0) return
        val x = g.x / m; val y = g.y / m; val z = g.z / m
        val r = GasFree.radius(g.volume).toFloat().toDouble()
        val held = m.toFloat()
        // Out of the world, gas too thin to see disperses at once, as thin gas does under open sky.
        if (GasFree.outside(level, y) && GasFree.thin(held, r)) return
        val pool = lf.pools[k]
        // At most CAP parcels go in one tick, which keeps a packet within MAX_ENTRIES.
        if (pool.full && (lf.goneIds.size >= GasFree.CAP || !makeRoom(level, lf, k))) {
            merge(pool, nearest(pool, x, y, z, -1), g.vx / m, g.vy / m, g.vz / m, r, held)
            return
        }
        val i = pool.add(lf.nextId++, x, y, z, g.vx / m, g.vy / m, g.vz / m, r, held)
        pool.dirty[i] = true
    }

    /**
     * Frees a slot: the smallest parcel out of the build height merges into its nearest parcel. Only gas out of the
     * world moves this way, so gas inside it stays where a cell can take it. False when every parcel is inside.
     */
    private fun makeRoom(level: ServerLevel, lf: LevelFree, k: Int): Boolean {
        val pool = lf.pools[k]
        val p = pool.p
        var a = -1
        for (i in 0 until p.n) if (GasFree.outside(level, p.y[i]) && (a < 0 || p.held[i] < p.held[a])) a = i
        if (a < 0) return false
        val b = nearest(pool, p.x[a], p.y[a], p.z[a], a)
        if (b < 0) return false
        merge(pool, b, p.vx[a], p.vy[a], p.vz[a], p.r[a], p.held[a])
        lf.goneIds.add(pool.ids[a])
        lf.goneKinds.add(k)
        lf.goneChunks.add(ChunkPos.asLong(Mth.floor(p.x[a]) shr 4, Mth.floor(p.z[a]) shr 4))
        pool.removeAt(a)
        return true
    }

    private fun nearest(pool: FreeParcels, x: Double, y: Double, z: Double, except: Int): Int {
        val p = pool.p
        var best = -1
        var bestSq = Double.MAX_VALUE
        for (i in 0 until p.n) {
            if (i == except) continue
            val dx = p.x[i] - x; val dy = p.y[i] - y; val dz = p.z[i] - z
            val d = dx * dx + dy * dy + dz * dz
            if (d < bestSq) { bestSq = d; best = i }
        }
        return best
    }

    /** Adds gas to parcel [j] where it is; momentum and volume add up, so the velocity is the mass-weighted mean. */
    @Suppress("LongParameterList") // A target, a velocity and the gas.
    private fun merge(pool: FreeParcels, j: Int, vx: Double, vy: Double, vz: Double, r: Double, held: Float) {
        check(j >= 0) { "no parcel to merge into" }
        val p = pool.p
        val total = p.held[j] + held
        val wj = p.held[j] / total.toDouble()
        val w = held / total.toDouble()
        pool.set(
            j, p.x[j], p.y[j], p.z[j],
            p.vx[j] * wj + vx * w, p.vy[j] * wj + vy * w, p.vz[j] * wj + vz * w,
            GasFree.radius(GasFree.volume(p.r[j]) + GasFree.volume(r)), total,
        )
        pool.dirty[j] = true
    }

    private fun send(level: ServerLevel, lf: LevelFree) {
        var count = lf.goneIds.size
        for (pool in lf.pools) for (i in 0 until pool.p.n) if (pool.dirty[i]) count++
        if (count == 0) return
        recipients.clear()
        for (n in 0 until lf.goneChunks.size) addRecipients(level, lf.goneChunks.getLong(n))
        for (pool in lf.pools) for (i in 0 until pool.p.n) {
            if (pool.dirty[i]) addRecipients(level, ChunkPos.asLong(Mth.floor(pool.p.x[i]) shr 4, Mth.floor(pool.p.z[i]) shr 4))
        }
        if (recipients.isNotEmpty()) SpellNetwork.sendGasFree(recipients) { buf -> write(buf, lf, count) }
        for (pool in lf.pools) pool.dirty.fill(false)
        lf.goneIds.clear(); lf.goneKinds.clear(); lf.goneChunks.clear()
    }

    private fun addRecipients(level: ServerLevel, chunk: Long) {
        recipients.addAll(level.chunkSource.chunkMap.getPlayers(ChunkPos(chunk), false))
    }

    /** Gone parcels first, as mass 0; then each new or changed parcel. */
    private fun write(buf: FriendlyByteBuf, lf: LevelFree, count: Int) {
        buf.writeVarInt(count)
        for (n in 0 until lf.goneIds.size) {
            buf.writeVarInt(lf.goneIds.getInt(n)); buf.writeByte(lf.goneKinds.getInt(n)); buf.writeFloat(0f)
        }
        for (k in KINDS.indices) {
            val pool = lf.pools[k]
            val p = pool.p
            for (i in 0 until p.n) {
                if (!pool.dirty[i]) continue
                buf.writeVarInt(pool.ids[i]); buf.writeByte(k); buf.writeFloat(p.held[i])
                buf.writeDouble(p.x[i]); buf.writeDouble(p.y[i]); buf.writeDouble(p.z[i])
                buf.writeFloat(p.vx[i].toFloat()); buf.writeFloat(p.vy[i].toFloat()); buf.writeFloat(p.vz[i].toFloat())
                buf.writeFloat(p.r[i].toFloat())
            }
        }
    }
}
