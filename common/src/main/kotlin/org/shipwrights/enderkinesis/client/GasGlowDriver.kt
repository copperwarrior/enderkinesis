// Client thread only: the tick and the entity light read run on the client game and render thread.
@file:OptIn(GameTickOnly::class)

package org.shipwrights.enderkinesis.client

import it.unimi.dsi.fastutil.longs.Long2FloatOpenHashMap
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import com.mojang.logging.LogUtils
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.client.renderer.LevelRenderer
import net.minecraft.client.renderer.LightTexture
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.SectionPos
import net.minecraft.world.entity.Entity
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.phys.shapes.Shapes
import org.joml.Vector3d
import org.shipwrights.enderkinesis.block.AncriteChainBlock
import org.shipwrights.enderkinesis.entity.ConstriliarMoveLog
import org.shipwrights.enderkinesis.spell.GasField
import org.shipwrights.enderkinesis.spell.GasJetTuning
import org.shipwrights.enderkinesis.spell.GasKind
import org.shipwrights.enderkinesis.spell.gasGlowAt
import org.shipwrights.enderkinesis.spell.gasGlowEmpty
import org.shipwrights.enderkinesis.spell.publishGasGlow
import org.shipwrights.enderkinesis.spell.publishedGasGlow
import org.valkyrienskies.core.api.ships.ClientShip
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.getShipManagingPos
import org.valkyrienskies.mod.common.shipObjectWorld
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.sqrt

/**
 * The client dynamic block light that the block-light hooks read: Drake Breath (cells and live breath parcels) and Great
 * Chain links. Each source floods into its own map; the shown light is the max of the two, and only changed sections
 * remesh. A directed breath sheds no cells in flight, so the parcels are the only source near a drake.
 */
object GasGlowDriver {
    private const val GLOW_MAX = 7
    // Gas amount per block below which nothing glows, so a fading cloud edge does not speckle the walls.
    private const val MIN_DENSITY = 0.02f
    // Levels lost for each block from a glowing cell: a level-7 cell reaches 3 open blocks.
    private const val FALLOFF = 2
    private const val OPAQUE = 15
    private const val MAX_SOURCES = 32768
    // Cells queued by one flood; the seeds already cost one each, so a scan visits at most both caps.
    private const val MAX_VISITS = 1 shl 16
    private const val SPHERE = 4.0 / 3.0 * Math.PI
    // The user accepts a glow that follows the gas slowly, for fewer remeshes.
    private const val SCAN_TICKS = 10
    private const val SECTIONS_PER_TICK = 3
    // A lit cell that moves by one level keeps its old level, so a cell that flips between two levels does not remesh.
    private const val HYSTERESIS = 1
    private const val SECTION_CELLS = 4096
    private const val SECTION_EDGE = 15
    private const val TICKS_PER_SECOND = 20
    private const val NO_CHANGE = Int.MIN_VALUE
    private const val SKY_HALF = 0xFFFF0000.toInt()
    private const val BLOCK_HALF = 0xFFFF

    private val DIRECTIONS = Direction.entries.toTypedArray()
    private val GLOW_LOG = LogUtils.getLogger() // GLOW-DEBUG: strip

    /** A link gives what an ancrite chain block gives, with vanilla's block-light loss of 1 for each block. */
    private const val CHAIN_LIGHT = AncriteChainBlock.LIGHT_EMISSION
    private const val CHAIN_FALLOFF = 1
    /** The farthest block that a link lights: level 4 less 1 for each block reaches 3 blocks. */
    private const val CHAIN_REACH = CHAIN_LIGHT - CHAIN_FALLOFF
    // Off the gas scan tick, so the two scans do not share a tick.
    private const val CHAIN_SCAN_PHASE = 5
    private const val MAX_CHAIN_SEEDS = 4096
    private const val CHAIN_RANGE_SQR = 128.0 * 128.0

    // The shown map is the max of the per-source maps.
    private val desired = Long2ObjectOpenHashMap<ByteArray>()
    private val gasDesired = Long2ObjectOpenHashMap<ByteArray>()
    private val chainDesired = Long2ObjectOpenHashMap<ByteArray>()
    // One incremental chain flood: the touched sections, and the flood of the links that reach them.
    private val chainScratch = Long2ObjectOpenHashMap<ByteArray>()
    private val touched = LongOpenHashSet()
    // The map that seed, flood and put write.
    private var target = gasDesired
    private var chainCells = LongOpenHashSet()
    private var lastChainCells = LongOpenHashSet()
    private val linkAt = Vector3d()
    // Gas amount per block by packed position, summed from the field cells and the parcels.
    private val density = Long2FloatOpenHashMap()
    private var lastKey = Long.MIN_VALUE
    private var lastSection: ByteArray? = null
    // A queue for each glow level, so the flood spreads the brightest cells first, as the vanilla light engine does.
    private val buckets = Array(GLOW_MAX + 1) { LongArrayFIFOQueue() }
    private val from = BlockPos.MutableBlockPos()
    private val to = BlockPos.MutableBlockPos()
    private var hadJets = false
    private var tickNanos = 0L // GLOW-DEBUG: strip
    private val pool = ArrayList<ByteArray>()
    // First in, first out, so a cloud wider than the budget does not starve the sections late in hash order.
    private val pending = LongOpenHashSet()
    private val queue = LongArrayFIFOQueue()
    private val glowShipIds = LongOpenHashSet()
    private val glowShips = ArrayList<ClientShip>()
    private val probe = Vector3d()
    private var level: ClientLevel? = null
    private var lastChange = NO_CHANGE
    private var ticks = 0
    private var rebuilt = 0

    fun tick(mc: Minecraft) {
        val now = mc.level
        if (now !== level) forget(now)
        if (now == null) return
        val start = System.nanoTime() // GLOW-DEBUG: strip
        ticks++
        val change = GasFieldClient.changes(GasKind.DRAKE_BREATH)
        val jets = drakeJetsLive()
        // One more scan after the last breath parcel ends, so its glow clears.
        if ((change != lastChange || jets || hadJets) && ticks % SCAN_TICKS == 0) {
            lastChange = change
            hadJets = jets
            scan(now)
            merge()
            queueChanged()
        }
        if (ticks % SCAN_TICKS == CHAIN_SCAN_PHASE && chainCellsMoved(now)) updateChains(now)
        if (!queue.isEmpty) apply(mc.levelRenderer)
        resolveShips(now)
        tickNanos += System.nanoTime() - start // GLOW-DEBUG: strip
        if (ticks % TICKS_PER_SECOND == 0) {
            if (ConstriliarMoveLog.ENABLED) logBreathingDrake(mc, now) // GLOW-DEBUG: strip
            rebuilt = 0
            tickNanos = 0L // GLOW-DEBUG: strip
        }
    }

    // A new level remeshes all its sections, so the old glow drops with no dirty marks.
    private fun forget(now: ClientLevel?) {
        level = now
        recycle(desired)
        recycle(gasDesired)
        recycle(chainDesired)
        recycle(chainScratch)
        touched.clear()
        chainCells.clear()
        lastChainCells.clear()
        pending.clear()
        queue.clear()
        glowShipIds.clear()
        glowShips.clear()
        lastChange = NO_CHANGE
        hadJets = false
        if (publishedGasGlow().isNotEmpty()) publishGasGlow(Long2ObjectOpenHashMap())
    }

    private fun recycle(map: Long2ObjectOpenHashMap<ByteArray>) {
        val it = map.values.iterator()
        while (it.hasNext()) pool.add(it.next().also { a -> a.fill(0) })
        map.clear()
    }

    private fun beginFlood(map: Long2ObjectOpenHashMap<ByteArray>) {
        recycle(map)
        target = map
        lastKey = Long.MIN_VALUE
        lastSection = null
    }

    /** The link cells near the player; true when the set differs from the last check. */
    private fun chainCellsMoved(level: ClientLevel): Boolean {
        val swap = lastChainCells
        lastChainCells = chainCells
        chainCells = swap
        chainCells.clear()
        val player = Minecraft.getInstance().player ?: return lastChainCells.isNotEmpty()
        val bodies = level.shipObjectWorld.allBodies
        for (id in GreatChainClient.near(level)) {
            val body = bodies.getById(id) ?: continue
            body.renderTransform.toWorld.transformPosition(linkAt.set(0.0, 0.0, 0.0))
            addChainCell(player, linkAt.x, linkAt.y, linkAt.z)
        }
        val entries = GreatChainNativeClient.entries
        for (k in entries.indices) {
            if (!entries[k].drawn) continue
            val poses = entries[k].poses
            for (i in 0 until poses.count) addChainCell(player, poses.centreX(i), poses.centreY(i), poses.centreZ(i))
        }
        return chainCells != lastChainCells
    }

    private fun addChainCell(player: Entity, x: Double, y: Double, z: Double) {
        if (chainCells.size >= MAX_CHAIN_SEEDS || player.distanceToSqr(x, y, z) > CHAIN_RANGE_SQR) return
        chainCells.add(BlockPos.asLong(floor(x).toInt(), floor(y).toInt(), floor(z).toInt()))
    }

    /**
     * Floods again only the sections within [CHAIN_REACH] of a link cell that came or went. A cell's light comes only
     * from links within that reach, so a fresh flood of those links into a scratch map gives the exact values there.
     */
    private fun updateChains(level: ClientLevel) {
        touched.clear()
        markAround(chainCells, lastChainCells)
        markAround(lastChainCells, chainCells)
        if (touched.isEmpty()) return
        beginFlood(chainScratch)
        val it = chainCells.iterator()
        while (it.hasNext()) {
            val key = it.nextLong()
            if (reachesTouched(key)) seed(level, key, CHAIN_LIGHT)
        }
        flood(level, CHAIN_FALLOFF)
        val keys = touched.iterator()
        while (keys.hasNext()) {
            val key = keys.nextLong()
            chainDesired.remove(key)?.let { pool.add(it.also { a -> a.fill(0) }) }
            chainScratch.remove(key)?.let { chainDesired.put(key, it) }
            mergeSection(key)
            enqueue(key)
        }
        recycle(chainScratch)
    }

    /** Adds to [touched] the sections near each cell of [cells] that [other] does not hold. */
    private fun markAround(cells: LongOpenHashSet, other: LongOpenHashSet) {
        val it = cells.iterator()
        while (it.hasNext()) {
            val key = it.nextLong()
            if (!other.contains(key)) forSectionsInReach(key) { section -> touched.add(section); false }
        }
    }

    private fun reachesTouched(key: Long): Boolean = forSectionsInReach(key) { section -> touched.contains(section) }

    /** Calls [action] on each section within [CHAIN_REACH] of the cell [key] until it returns true. */
    private inline fun forSectionsInReach(key: Long, action: (Long) -> Boolean): Boolean {
        val x = BlockPos.getX(key); val y = BlockPos.getY(key); val z = BlockPos.getZ(key)
        val x0 = (x - CHAIN_REACH) shr 4; val x1 = (x + CHAIN_REACH) shr 4
        val y0 = (y - CHAIN_REACH) shr 4; val y1 = (y + CHAIN_REACH) shr 4
        val z0 = (z - CHAIN_REACH) shr 4; val z1 = (z + CHAIN_REACH) shr 4
        for (sx in x0..x1) for (sy in y0..y1) for (sz in z0..z1) if (action(SectionPos.asLong(sx, sy, sz))) return true
        return false
    }

    /** [desired] at one section = the max of the gas and chain maps there. */
    private fun mergeSection(key: Long) {
        desired.remove(key)?.let { pool.add(it.also { a -> a.fill(0) }) }
        val gas = gasDesired.get(key)
        val chain = chainDesired.get(key)
        val first = gas ?: chain ?: return
        val out = pool.removeLastOrNull() ?: ByteArray(SECTION_CELLS)
        System.arraycopy(first, 0, out, 0, SECTION_CELLS)
        if (gas != null && chain != null) for (i in 0 until SECTION_CELLS) if (chain[i] > out[i]) out[i] = chain[i]
        desired.put(key, out)
    }

    /** [desired] = the max of the gas and chain maps, cell by cell. */
    private fun merge() {
        recycle(desired)
        mergeFrom(gasDesired)
        mergeFrom(chainDesired)
    }

    private fun mergeFrom(map: Long2ObjectOpenHashMap<ByteArray>) {
        val it = map.long2ObjectEntrySet().fastIterator()
        while (it.hasNext()) {
            val e = it.next()
            val src = e.value
            val out = desired.get(e.longKey)
            if (out == null) {
                val copy = pool.removeLastOrNull() ?: ByteArray(SECTION_CELLS)
                System.arraycopy(src, 0, copy, 0, SECTION_CELLS)
                desired.put(e.longKey, copy)
                continue
            }
            for (i in 0 until SECTION_CELLS) if (src[i] > out[i]) out[i] = src[i]
        }
    }

    // The square root lifts thin gas, so a breath stream and its edges still glow softly.
    private fun glowLevel(amount: Float): Int =
        if (amount < MIN_DENSITY) 0 else (GLOW_MAX * sqrt(amount.coerceAtMost(1f)) + 0.5f).toInt()

    private fun drakeJetsLive(): Boolean {
        val jets = GasJetClient.emitters
        for (i in 0 until jets.size) if (jets[i].kind == GasKind.DRAKE_BREATH && jets[i].parcels.n > 0) return true
        return false
    }

    private fun scan(level: ClientLevel) {
        beginFlood(gasDesired)
        glowShipIds.clear()
        density.clear()
        addCells(level)
        addParcels()
        var sources = 0
        val it = density.long2FloatEntrySet().fastIterator()
        while (it.hasNext() && sources++ < MAX_SOURCES) {
            val e = it.next()
            val glow = glowLevel(e.floatValue)
            if (glow > 0) seed(level, e.longKey, glow)
        }
        flood(level, FALLOFF)
    }

    // A source inside an opaque block (a parcel that overlaps a wall) gives no light, so the far side stays dark.
    private fun seed(level: ClientLevel, key: Long, glow: Int) {
        val x = BlockPos.getX(key); val y = BlockPos.getY(key); val z = BlockPos.getZ(key)
        if (level.getBlockState(from.set(x, y, z)).getLightBlock(level, from) >= OPAQUE) return
        if (glow <= glowIn(x, y, z)) return
        put(x, y, z, glow)
        buckets[glow].enqueue(key)
    }

    /**
     * Spreads the seeds over face neighbours like the vanilla block-light engine, brightest first: each step costs
     * max([falloff], light block), and an occluding face pair stops it. Positions are in the frame of the source, so
     * the block reads hit the shipyard for ship gas.
     */
    private fun flood(level: ClientLevel, falloff: Int) {
        var visits = 0
        for (glow in GLOW_MAX downTo 1) {
            val q = buckets[glow]
            while (!q.isEmpty) {
                val key = q.dequeueLong()
                if (glow <= falloff || visits >= MAX_VISITS) continue
                val x = BlockPos.getX(key); val y = BlockPos.getY(key); val z = BlockPos.getZ(key)
                // A brighter seed reached this cell after it was queued; that entry spreads it instead.
                if (glowIn(x, y, z) != glow) continue
                val state = level.getBlockState(from.set(x, y, z))
                for (dir in DIRECTIONS) {
                    to.setWithOffset(from, dir)
                    val next = level.getBlockState(to)
                    val left = glow - maxOf(falloff, next.getLightBlock(level, to))
                    if (left <= 0 || left <= glowIn(to.x, to.y, to.z) || occludes(level, state, next, dir)) continue
                    put(to.x, to.y, to.z, left)
                    buckets[left].enqueue(to.asLong())
                    visits++
                }
            }
        }
    }

    // Mirrors LightEngine.shapeOccludes, which is protected.
    private fun occludes(level: ClientLevel, state: BlockState, next: BlockState, dir: Direction): Boolean {
        val a = occluder(state); val b = occluder(next)
        if (!a && !b) return false
        val fromFace = if (a) state.getFaceOcclusionShape(level, from, dir) else Shapes.empty()
        val toFace = if (b) next.getFaceOcclusionShape(level, to, dir.opposite) else Shapes.empty()
        return Shapes.faceShapeOccludes(fromFace, toFace)
    }

    private fun occluder(state: BlockState): Boolean = state.canOcclude() && state.useShapeForLightOcclusion()

    private fun glowIn(x: Int, y: Int, z: Int): Int {
        val key = SectionPos.asLong(x shr 4, y shr 4, z shr 4)
        val section = lastSection?.takeIf { key == lastKey } ?: target.get(key) ?: return 0
        return section[((y and SECTION_EDGE) shl 8) or ((z and SECTION_EDGE) shl 4) or (x and SECTION_EDGE)].toInt()
    }

    private fun addCells(level: ClientLevel) {
        val minY = level.minBuildHeight
        val chunks = GasFieldClient.cells(GasKind.DRAKE_BREATH).long2ObjectEntrySet().fastIterator()
        while (chunks.hasNext()) {
            val chunk = chunks.next()
            val cx = ChunkPos.getX(chunk.longKey); val cz = ChunkPos.getZ(chunk.longKey)
            var lit = false
            val cells = chunk.value.int2FloatEntrySet().fastIterator()
            while (cells.hasNext()) {
                val cell = cells.next()
                if (cell.floatValue < MIN_DENSITY) continue
                val i = cell.intKey
                density.addTo(BlockPos.asLong(GasField.cellX(cx, i), GasField.cellY(minY, i), GasField.cellZ(cz, i)), cell.floatValue)
                lit = true
            }
            if (lit) level.getShipManagingPos(cx, cz)?.let { glowShipIds.add(it.id) }
        }
    }

    /**
     * A parcel glows by its own density (gas over its sphere), in its frame (shipyard on a ship). A floor of one block
     * made the dense stream at the mouth too faint to light the drake.
     */
    private fun addParcels() {
        val jets = GasJetClient.emitters
        for (j in 0 until jets.size) {
            val e = jets[j]
            if (e.kind != GasKind.DRAKE_BREATH) continue
            // The nozzle is the densest point of the stream, and the parcels leave it up to a block ahead.
            if (e.active && !e.free) density.addTo(BlockPos.asLong(floor(e.px).toInt(), floor(e.py).toInt(), floor(e.pz).toInt()), 1f)
            val ps = e.parcels
            for (i in 0 until ps.n) {
                if (ps.held[i] <= 0f) continue
                val r = ps.r[i].coerceAtLeast(GasJetTuning.R0)
                val amount = (ps.held[i] / (SPHERE * r * r * r)).toFloat()
                density.addTo(BlockPos.asLong(floor(ps.x[i]).toInt(), floor(ps.y[i]).toInt(), floor(ps.z[i]).toInt()), amount)
                if (ps.frame[i] != 0L) glowShipIds.add(ps.frame[i])
            }
        }
    }

    private fun put(x: Int, y: Int, z: Int, glow: Int) {
        val key = SectionPos.asLong(x shr 4, y shr 4, z shr 4)
        val section = lastSection?.takeIf { key == lastKey } ?: sectionFor(key)
        val i = ((y and SECTION_EDGE) shl 8) or ((z and SECTION_EDGE) shl 4) or (x and SECTION_EDGE)
        if (glow > section[i]) section[i] = glow.toByte()
    }

    private fun sectionFor(key: Long): ByteArray {
        val section = target.get(key) ?: (pool.removeLastOrNull() ?: ByteArray(SECTION_CELLS)).also { target.put(key, it) }
        lastKey = key
        lastSection = section
        return section
    }

    // GLOW-DEBUG: strip (whole function)
    private fun logBreathingDrake(mc: Minecraft, level: ClientLevel) {
        val jets = GasJetClient.emitters
        for (j in 0 until jets.size) {
            val e = jets[j]
            if (e.kind != GasKind.DRAKE_BREATH || !e.hand || !e.active) continue
            // A hand jet id is the entity id; leak jets set bits above it.
            val drake = level.getEntity(e.id.toInt()) ?: continue
            val at = drake.getLightProbePosition(1f)
            val px = floor(at.x).toInt(); val py = floor(at.y).toInt(); val pz = floor(at.z).toInt()
            val packed = mc.entityRenderDispatcher.getRenderer(drake).getPackedLightCoords(drake, 1f)
            val ps = e.parcels
            var nearest = Double.MAX_VALUE
            for (i in 0 until ps.n) nearest = minOf(nearest, at.distanceToSqr(ps.x[i], ps.y[i], ps.z[i]))
            GLOW_LOG.info(
                "[GasGlow] drake {} frame {} probe {},{},{} glow {} mouth {} mouthGlow {} probeToMouth {} parcels {} nearestParcel {} " +
                    "packed {} block {} sky {} | sections/s {} lit {} queued {} tickMs/s {}",
                drake.id, e.frame, px, py, pz, gasGlowAt(px, py, pz),
                String.format(java.util.Locale.ROOT, "%.2f,%.2f,%.2f", e.px, e.py, e.pz),
                gasGlowAt(floor(e.px).toInt(), floor(e.py).toInt(), floor(e.pz).toInt()),
                String.format(java.util.Locale.ROOT, "%.2f", at.distanceTo(net.minecraft.world.phys.Vec3(e.px, e.py, e.pz))),
                ps.n, String.format(java.util.Locale.ROOT, "%.2f", if (ps.n > 0) sqrt(nearest) else -1.0),
                packed, LightTexture.block(packed), LightTexture.sky(packed),
                rebuilt, publishedGasGlow().size, queue.size(), String.format(java.util.Locale.ROOT, "%.3f", tickNanos / 1.0e6),
            )
            return
        }
    }

    private fun enqueue(key: Long) {
        if (pending.add(key)) queue.enqueue(key)
    }

    private fun queueChanged() {
        val shown = publishedGasGlow()
        val want = desired.long2ObjectEntrySet().fastIterator()
        while (want.hasNext()) {
            val e = want.next()
            if (!shown.get(e.longKey).contentEquals(e.value)) enqueue(e.longKey)
        }
        val have = shown.keys.iterator()
        while (have.hasNext()) {
            val key = have.nextLong()
            if (!desired.containsKey(key)) enqueue(key)
        }
    }

    private fun apply(renderer: LevelRenderer) {
        var sections = publishedGasGlow()
        var copied = false
        var budget = SECTIONS_PER_TICK
        while (!queue.isEmpty && budget > 0) {
            val key = queue.dequeueLong()
            pending.remove(key)
            val want = desired.get(key)
            val have = sections.get(key)
            val lit = want ?: have ?: continue
            if (have != null && want != null) {
                if (markChanged(renderer, key, have, want)) budget--
                continue
            }
            if (!copied) { sections = Long2ObjectOpenHashMap(sections); copied = true }
            if (want != null) sections.put(key, want.copyOf()) else sections.remove(key)
            markChanged(renderer, key, null, lit)
            budget--
        }
        if (copied) publishGasGlow(sections)
    }

    /** Copies [want] into [have] when given, then marks the section and each neighbour that a changed edge cell lights. */
    private fun markChanged(renderer: LevelRenderer, key: Long, have: ByteArray?, want: ByteArray): Boolean {
        var minX = SECTION_EDGE; var minY = SECTION_EDGE; var minZ = SECTION_EDGE
        var maxX = 0; var maxY = 0; var maxZ = 0
        var any = false
        for (i in 0 until SECTION_CELLS) {
            if (have != null) {
                val old = have[i].toInt(); val new = want[i].toInt()
                if (old == new || (old != 0 && new != 0 && abs(new - old) <= HYSTERESIS)) continue
                have[i] = want[i]
            } else if (want[i].toInt() == 0) continue
            val x = i and SECTION_EDGE; val z = (i shr 4) and SECTION_EDGE; val y = i shr 8
            if (x < minX) minX = x; if (x > maxX) maxX = x
            if (y < minY) minY = y; if (y > maxY) maxY = y
            if (z < minZ) minZ = z; if (z > maxZ) maxZ = z
            any = true
        }
        if (!any) return false
        val sx = SectionPos.x(key); val sy = SectionPos.y(key); val sz = SectionPos.z(key)
        dirty(renderer, sx, sy, sz)
        // Face neighbours only: a diagonal neighbour gets a stale AO corner until its next rebuild, which the user accepts.
        if (minX == 0) dirty(renderer, sx - 1, sy, sz)
        if (maxX == SECTION_EDGE) dirty(renderer, sx + 1, sy, sz)
        if (minY == 0) dirty(renderer, sx, sy - 1, sz)
        if (maxY == SECTION_EDGE) dirty(renderer, sx, sy + 1, sz)
        if (minZ == 0) dirty(renderer, sx, sy, sz - 1)
        if (maxZ == SECTION_EDGE) dirty(renderer, sx, sy, sz + 1)
        return true
    }

    private fun dirty(renderer: LevelRenderer, sx: Int, sy: Int, sz: Int) {
        renderer.setSectionDirty(sx, sy, sz)
        rebuilt++
    }

    private fun resolveShips(level: ClientLevel) {
        glowShips.clear()
        if (glowShipIds.isEmpty()) return
        val loaded = level.shipObjectWorld.loadedShips
        val ids = glowShipIds.iterator()
        while (ids.hasNext()) (loaded.getById(ids.nextLong()) as? ClientShip)?.let { glowShips.add(it) }
    }

    /**
     * Adds the glow of ship gas to an entity's packed light. The light engine hook already gives world gas, but an
     * entity beside a ship stands in world space, so its probe must go into the shipyard of each ship.
     */
    @JvmStatic
    fun withShipGlow(packedLight: Int, entity: Entity, partialTick: Float): Int {
        if (glowShips.isEmpty() || gasGlowEmpty()) return packedLight
        val at = entity.getLightProbePosition(partialTick)
        return withShipGlow(packedLight, at.x, at.y, at.z)
    }

    /** [withShipGlow] for a world point. Render thread. */
    fun withShipGlow(packedLight: Int, x: Double, y: Double, z: Double): Int {
        if (glowShips.isEmpty() || gasGlowEmpty()) return packedLight
        var glow = 0
        for (i in 0 until glowShips.size) {
            val ship = glowShips[i]
            if (!ship.worldAABB.containsPoint(x, y, z)) continue
            ship.renderTransform.worldToShip.transformPosition(probe.set(x, y, z))
            glow = maxOf(glow, gasGlowAt(floor(probe.x).toInt(), floor(probe.y).toInt(), floor(probe.z).toInt()))
        }
        // Keep the sky half and any finer block light that VS2 ship lighting wrote in the low half.
        return if (glow == 0) packedLight else (packedLight and SKY_HALF) or maxOf(packedLight and BLOCK_HALF, glow shl 4)
    }
}
