package org.shipwrights.enderkinesis.worldgen.fragment

import org.shipwrights.enderkinesis.util.ShipDeleteListener
import org.shipwrights.enderkinesis.util.onServerLevelPostTick
import org.shipwrights.enderkinesis.util.staticDebug // STATIC-DEBUG: strip
import com.mojang.logging.LogUtils
import dev.architectury.event.events.common.LifecycleEvent
import it.unimi.dsi.fastutil.longs.LongArrayList
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import java.util.concurrent.ConcurrentLinkedQueue
import net.minecraft.core.BlockPos
import net.minecraft.core.registries.Registries
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket
import net.minecraft.resources.ResourceKey
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.TicketType
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.EmptyBlockGetter
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import org.joml.Quaterniond
import org.joml.Quaterniondc
import org.joml.Vector3dc
import org.joml.Vector3d
import org.joml.Vector2i
import org.joml.Vector3i
import org.shipwrights.enderkinesis.body.CrepusculightHang
import org.shipwrights.enderkinesis.body.GREAT_CHAIN_MAX_LINKS
import org.shipwrights.enderkinesis.body.GreatChainNative
import org.shipwrights.enderkinesis.body.GreatChains
import org.shipwrights.enderkinesis.body.MundaneConcretions
import org.shipwrights.enderkinesis.body.NO_SHIP
import org.shipwrights.enderkinesis.body.UnitState
import org.shipwrights.enderkinesis.body.bodyUnits
import org.shipwrights.enderkinesis.body.uniformRotation
import org.shipwrights.enderkinesis.dimension.YgannAbyss
import org.shipwrights.enderkinesis.entity.spawnNameEater
import org.shipwrights.enderkinesis.registry.EKBlocks
import org.shipwrights.enderkinesis.util.PostLoadSweep
import org.valkyrienskies.core.api.chains.ChainLifecycle
import org.valkyrienskies.core.api.ships.ServerShip
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.core.api.world.ServerShipWorld
import org.valkyrienskies.core.impl.config.VSCoreConfig
import org.valkyrienskies.mod.common.BlockStateInfo
import org.valkyrienskies.mod.common.ValkyrienSkiesMod
import org.valkyrienskies.mod.common.VS2ChunkAllocator
import org.valkyrienskies.mod.common.dimensionId
import org.valkyrienskies.mod.common.networking.sendRestartChunkUpdates
import org.valkyrienskies.mod.common.networking.sendStopChunkUpdates
import org.valkyrienskies.mod.common.playerWrapper
import org.valkyrienskies.mod.common.shipObjectWorld
import org.valkyrienskies.mod.common.vsCore

/**
 * Builds the Ygann fragments that [YgannFragmentPiece] queues: quarry slot → source chunk tickets → harvest →
 * a new static ship filled over several ticks → concretions → dynamic once they are welded.
 * Source chunks come from each dimension's own chunk pipeline; the server thread never waits on generation.
 */
@OptIn(GameTickOnly::class)
object YgannFragments : ShipDeleteListener {
    private val LOG = LogUtils.getLogger()

    // Value is the chunk itself, so each slot chunk holds exactly one ticket of ours.
    private val TICKET: TicketType<ChunkPos> = TicketType.create("enderkinesis_ygann_fragment", Comparator.comparingLong(ChunkPos::toLong))

    /** Jobs that hold source tickets or build at one time. Each loads 3x3 chunks plus vanilla's ring. */
    private const val MAX_ACTIVE_JOBS = 2
    /** A village queues many ships at once; the shared per-tick caps below still bound the tick cost. */
    private const val VILLAGE_ACTIVE_JOBS = 4
    /** Queued jobs whose slot tickets go out early, so their source chunks generate while other jobs build. */
    private const val PREFETCH_JOBS = 2
    private const val HARVESTS_PER_TICK = 1
    // Each block still runs the VS2 mass and shape hook in LevelChunk.setBlockState. Clients see nothing until the
    // whole-chunk send, so this cap sets only the tick cost.
    private const val BLOCKS_PER_TICK = 1024

    /** Quarry cells that one harvest step reads; the cut takes several ticks. */
    private const val HARVEST_READS_PER_TICK = 4096
    private const val MAX_TRIES = 6
    private const val MAX_QUARRIES = 64

    /** Blocks between two layers of one slot. */
    private const val LAYER_GAP = 2

    /** Safety caps, not delays: a chunk that never loads or a weld that never comes must not hold a job forever. */
    private const val LOAD_CAP_TICKS = 6000
    private const val WELD_CAP_TICKS = 1200

    /** Pair checks are a poll of loaded state, not a wait; a link plan is costly, so few run in one check. */
    private const val PAIR_CHECK_TICKS = 20L

    /** Rows of air over a seated house's roof, past the template's own height. */
    private const val HOUSE_HEADROOM_SPARE = 2

    /** The 60 kg that CrepusculightChains is tuned for, when VS2 has no mass for the lamp. */
    private const val DEFAULT_LAMP_MASS = 60.0
    private const val LINKS_PER_CHECK = 1

    // Ship flags: no neighbour or shape updates, so cut edges do not pop plants or start fluids.
    internal const val PLACE_FLAGS = Block.UPDATE_CLIENTS or Block.UPDATE_KNOWN_SHAPE

    private class SiteBatch(val startKey: Long, val sites: List<FragmentSite>)

    // Worldgen threads add; the server thread drains.
    private val incoming = ConcurrentLinkedQueue<SiteBatch>()

    // Server thread only.
    private val cursor = BlockPos.MutableBlockPos()
    private var harvestsLeft = 0
    private var blocksLeft = 0
    private val shipIndex = PostLoadSweep()

    /** Server thread only. Not saved: a stop before VS makes the chain leaves it without lamps. */
    private class LampWait(val chainId: Long, val lamps: Int, val unitKey: String, val deadline: Long)
    private val lampWaits = ArrayList<LampWait>()

    /** Ticks a lamp hang waits for VS to make its chain; a pending chain is made within a few physics ticks. */
    private const val LAMP_WAIT_TICKS = 200L

    fun init() {
        LifecycleEvent.SERVER_LEVEL_LOAD.register { level -> if (level.dimension() == YgannAbyss.LEVEL_KEY) shipIndex.schedule(level) }
        onServerLevelPostTick { level -> if (level.dimension() == YgannAbyss.LEVEL_KEY) tick(level) }
        // Fabric fires SERVER_LEVEL_SAVE after the SavedData write; SERVER_STOPPING runs before the final save.
        LifecycleEvent.SERVER_LEVEL_SAVE.register { level -> if (level.dimension() == YgannAbyss.LEVEL_KEY) drainIncoming(level) }
        LifecycleEvent.SERVER_STOPPING.register { server -> server.getLevel(YgannAbyss.LEVEL_KEY)?.let(::drainIncoming) }
    }

    /** In singleplayer the JVM lives across worlds. Tickets and jobs belong to the old world's levels and go with them. */
    fun clearSession() {
        incoming.clear()
        shipIndex.clear()
        lampWaits.clear()
    }

    override fun onShipDeleted(server: MinecraftServer, ship: ServerShip) {
        server.getLevel(YgannAbyss.LEVEL_KEY)?.let { YgannFragmentData.get(it).forgetShip(ship.id) }
    }

    /** Worldgen entry point; any thread. */
    fun queueSites(startKey: Long, sites: List<FragmentSite>) {
        incoming.add(SiteBatch(startKey, sites))
    }

    private fun drainIncoming(level: ServerLevel) {
        if (incoming.isEmpty()) return
        val data = YgannFragmentData.get(level)
        while (true) {
            val batch = incoming.poll() ?: break
            if (!data.startsSeen.add(batch.startKey)) continue
            val village = batch.sites.first().village
            val pairs = if (village == 0L) clusterPairs(batch.sites) else villagePairs(batch.sites)
            if (village != 0L) data.villages.put(village, VillageRecord(village, batch.sites))
            val keys = fragmentUnitKeys(batch.sites, pairs)
            for (site in batch.sites) data.jobs.add(FragmentJob(site).also { job -> keys[site.seed]?.let { job.unitKey = it } })
            data.pairs.addAll(pairs)
            data.setDirty()
        }
    }

    private fun tick(level: ServerLevel) {
        drainIncoming(level)
        val data = YgannFragmentData.get(level)
        if (shipIndex.isDue(level)) joinUnitShips(level, data)
        if (level.gameTime % PAIR_CHECK_TICKS == 0L && data.pairs.isNotEmpty()) tickPairs(level, data)
        if (lampWaits.isNotEmpty()) hangWaitingLamps(level)
        if (data.jobs.isEmpty()) return
        harvestsLeft = HARVESTS_PER_TICK
        blocksLeft = BLOCKS_PER_TICK
        var active = data.jobs.count { it.stage == FragmentStage.LOADING || it.stage == FragmentStage.BUILDING }
        var prefetched = data.jobs.count { it.stage == FragmentStage.QUEUED && it.ticketsHeld }
        var sources: List<ServerLevel>? = null
        val jobs = data.jobs.iterator()
        while (jobs.hasNext()) {
            val job = jobs.next()
            val before = job.stage
            val done = when (job.stage) {
                FragmentStage.QUEUED -> {
                    val cap = if (job.site.village != 0L) VILLAGE_ACTIVE_JOBS else MAX_ACTIVE_JOBS
                    if (active < cap) {
                        val held = job.ticketsHeld
                        val pool = sources ?: level.server.ygannFragmentSources().also { sources = it }
                        if (start(level, data, job, pool)) {
                            active++
                            if (held) prefetched--
                        }
                    } else if (prefetched < PREFETCH_JOBS && !job.ticketsHeld) {
                        val pool = sources ?: level.server.ygannFragmentSources().also { sources = it }
                        if (claimSlot(level, data, job, pool)) prefetched++
                    }
                    job.tries > MAX_TRIES
                }
                FragmentStage.LOADING -> load(level, data, job)
                FragmentStage.BUILDING -> build(level, data, job)
                FragmentStage.WELDING -> weld(level, data, job)
            }
            if (done) {
                sourceOf(level, job)?.let { source -> releaseTickets(source, job) }
                jobs.remove()
            }
            if (done || job.stage != before || job.stage == FragmentStage.BUILDING) data.setDirty()
        }
    }

    private fun sourceOf(level: ServerLevel, job: FragmentJob): ServerLevel? {
        val id = job.sourceDim ?: return null
        return level.server.getLevel(ResourceKey.create(Registries.DIMENSION, ResourceLocation(id)))
    }

    /** Moves the job to LOADING on its slot; a prefetched job keeps the slot it already holds. */
    private fun start(level: ServerLevel, data: YgannFragmentData, job: FragmentJob, sources: List<ServerLevel>): Boolean {
        if (!job.ticketsHeld && !claimSlot(level, data, job, sources)) return false
        job.stage = FragmentStage.LOADING
        return true
    }

    /** Picks a source dimension and a free quarry slot, then asks the source's chunk system for the slot. */
    private fun claimSlot(level: ServerLevel, data: YgannFragmentData, job: FragmentJob, sources: List<ServerLevel>): Boolean {
        if (sources.isEmpty()) return false
        val source = sources[Math.floorMod(hashOf(job.site.seed, job.tries.toLong()), sources.size.toLong()).toInt()]
        val dimension = source.dimension().location().toString()
        val used = data.slotsOf(dimension)
        val busy = data.jobs.filter {
            it !== job && it.sourceDim == dimension && (it.stage != FragmentStage.QUEUED || it.ticketsHeld)
        }.map { it.slotKey }
        for (q in 0 until MAX_QUARRIES) {
            val corner = quarryCorner(level.seed, dimension, q)
            if (VS2ChunkAllocator.isChunkInShipyardCompanion(corner.chunkX, corner.chunkZ)) continue
            val free = (0 until SLOTS_PER_QUARRY).filter { s ->
                val key = slotKeyOf(q, s)
                used.get(key) != SLOT_EXHAUSTED && key !in busy
            }
            if (free.isEmpty()) continue
            job.sourceDim = dimension
            job.quarryIndex = q
            job.slot = free[Math.floorMod(mix64(job.site.seed + job.tries), free.size.toLong()).toInt()]
            job.slotChunksKnown = false
            job.spotY = NO_SPOT
            job.waitTicks = 0
            addTickets(source, level, job)
            return true
        }
        LOG.warn("Ygann fragment: no free quarry slot in {}", dimension)
        job.tries++
        return false
    }

    /** Every level of a server has the world seed, so any level gives the same quarry. */
    private fun resolveSlot(level: ServerLevel, job: FragmentJob) {
        if (job.slotChunksKnown) return
        val corner = quarryCorner(level.seed, checkNotNull(job.sourceDim), job.quarryIndex)
        job.slotChunkX = corner.slotChunkX(job.slot)
        job.slotChunkZ = corner.slotChunkZ(job.slot)
        job.slotChunksKnown = true
    }

    private fun addTickets(source: ServerLevel, level: ServerLevel, job: FragmentJob) {
        if (job.ticketsHeld) return
        resolveSlot(level, job)
        val x0 = job.slotChunkX
        val z0 = job.slotChunkZ
        for (x in x0 until x0 + SLOT_CHUNKS) for (z in z0 until z0 + SLOT_CHUNKS) {
            val pos = ChunkPos(x, z)
            // Distance 0 gives ticket level 33: FULL but not ticking, so quarry blocks and mobs stay still.
            source.chunkSource.addRegionTicket(TICKET, pos, 0, pos)
        }
        job.ticketsHeld = true
    }

    private fun releaseTickets(source: ServerLevel, job: FragmentJob) {
        if (!job.ticketsHeld) return
        resolveSlot(source, job)
        val x0 = job.slotChunkX
        val z0 = job.slotChunkZ
        for (x in x0 until x0 + SLOT_CHUNKS) for (z in z0 until z0 + SLOT_CHUNKS) {
            val pos = ChunkPos(x, z)
            source.chunkSource.removeRegionTicket(TICKET, pos, 0, pos)
        }
        job.ticketsHeld = false
    }

    private fun slotReady(source: ServerLevel, level: ServerLevel, job: FragmentJob): Boolean {
        resolveSlot(level, job)
        val x0 = job.slotChunkX
        val z0 = job.slotChunkZ
        for (x in x0 until x0 + SLOT_CHUNKS) for (z in z0 until z0 + SLOT_CHUNKS) {
            if (source.chunkSource.getChunkNow(x, z) == null) return false
        }
        return true
    }

    /** Returns true when the job is finished or dropped. */
    private fun load(level: ServerLevel, data: YgannFragmentData, job: FragmentJob): Boolean {
        val source = sourceOf(level, job) ?: return retry(level, data, job, null)
        addTickets(source, level, job)
        if (!slotReady(source, level, job)) {
            if (++job.waitTicks > LOAD_CAP_TICKS) {
                LOG.warn("Ygann fragment: quarry slot {}/{} of {} did not load", job.quarryIndex, job.slot, job.sourceDim)
                return retry(level, data, job, source)
            }
            return false
        }
        if (harvestsLeft <= 0) return false
        harvestsLeft--
        val cut = job.cut ?: run {
            val outline = FragmentOutline(job.site.seed, job.site.radius.toDouble())
            val spot = if (job.spotY == NO_SPOT) pickSpot(level, data, job, source, outline) else
                FragmentSpot(job.spotX, job.spotY, job.spotZ, job.headroom, job.spotY - outline.maxDepth)
            if (spot == null) return retry(level, data, job, source)
            FragmentHarvest.startCut(source, spot, outline, job.site.seed).also { job.cut = it }
        }
        FragmentHarvest.readRows(source, cut, HARVEST_READS_PER_TICK)
        if (!cut.done) return false
        job.cut = null
        val house = if (job.site.kind == SiteKind.PLAIN) null else seatTemplate(level, job.site) ?: return true
        val harvest = FragmentHarvest.finishCut(cut, chainLoadOn(data.pairs, job.site.seed, lampMass()), house)
        releaseTickets(source, job)
        if (harvest == null) {
            if (house != null) LOG.info("Ygann village {} {}: the spot cannot seat it; another spot", job.site.kind, job.site.seed)
            return retry(level, data, job, source)
        }
        job.harvest = harvest
        job.sectionsDone = 0
        job.sectionCell = 0
        job.stage = FragmentStage.BUILDING
        return false
    }

    private fun pickSpot(level: ServerLevel, data: YgannFragmentData, job: FragmentJob, source: ServerLevel, outline: FragmentOutline): FragmentSpot? {
        val used = data.slotsOf(checkNotNull(job.sourceDim))
        resolveSlot(level, job)
        val x0 = job.slotChunkX
        val z0 = job.slotChunkZ
        val needs = if (job.site.kind == SiteKind.PLAIN) {
            null
        } else {
            val seat = seatTemplate(level, job.site) ?: return null
            val t = seat.blocks
            // The temple reaches the cap: its spire tip then sits on the top grid row.
            val headroom = (t.sizeY - seat.groundRow + HOUSE_HEADROOM_SPARE).coerceAtMost(FragmentHarvest.MAX_HEADROOM)
            SpotNeeds(headroom, t.sizeX / 2, t.sizeZ / 2, seat)
        }
        val spot = FragmentHarvest.pickSpot(source, x0, z0, outline, used.get(job.slotKey), job.site.seed, needs)
        if (spot == null) {
            used.put(job.slotKey, SLOT_EXHAUSTED)
            return null
        }
        // The layer counts as used at once, so a retry never cuts the same blocks twice.
        used.put(job.slotKey, spot.bottomY - LAYER_GAP)
        if (!spot.seats) {
            LOG.info("Ygann village {} {}: no spot in the slot can seat it; another spot", job.site.kind, job.site.seed)
            return null
        }
        job.spotX = spot.x
        job.spotY = spot.y
        job.spotZ = spot.z
        job.headroom = spot.headroom
        return spot
    }

    /** The template that [site] seats on its fragment; null, with a warning, when it is missing. */
    private fun seatTemplate(level: ServerLevel, site: FragmentSite): SeatTemplate? {
        val id = when (site.kind) {
            SiteKind.HOUSE -> NameEaterVillageStructure.houseVariant(site.variant).id
            SiteKind.TEMPLE -> TempleSource.TEMPLE_ID
            SiteKind.OBELISK -> NameEaterVillageStructure.OBELISK_ID
            SiteKind.PAGODA -> NameEaterVillageStructure.PAGODA_ID
            SiteKind.PLAIN -> return null
        }
        val blocks = TemplateBlocks.load(level.structureManager, id)
        if (blocks == null) {
            LOG.warn("Ygann village: template {} is missing", id)
            return null
        }
        return if (site.kind == SiteKind.TEMPLE) TempleSource.seat(blocks) else SeatTemplate(blocks)
    }

    private fun retry(level: ServerLevel, data: YgannFragmentData, job: FragmentJob, source: ServerLevel?): Boolean {
        source?.let { releaseTickets(it, job) }
        job.cut = null
        // A started ship is tied to its spot; another slot would mix two cuts in one hull.
        if (job.shipId != NO_SHIP) return release(level, data, job)
        job.tries++
        job.stage = FragmentStage.QUEUED
        job.spotY = NO_SPOT
        return job.tries > MAX_TRIES
    }

    private fun build(level: ServerLevel, data: YgannFragmentData, job: FragmentJob): Boolean {
        // A restart loses the harvested blocks; the saved spot gives the same blocks again.
        val harvest = job.harvest ?: run {
            job.stage = FragmentStage.LOADING
            return false
        }
        if (job.shipId == NO_SHIP && !createShip(level, job)) return true
        val grid = harvest.grid
        val sections = GridSections(
            job.baseX - harvest.centreX, job.baseY - harvest.centreY, job.baseZ - harvest.centreZ, grid.sizeX, grid.sizeY, grid.sizeZ,
        )
        if (!targetChunksReady(level, job, sections)) return false
        val chunks = stalledChunks(sections)
        stallNewWatchers(level, job, chunks)
        // VS2's onSetBlock queues a split (with a debug log) per block; queue one split per tick instead.
        ValkyrienSkiesMod.splitHandler.withoutQueuingSplits(level, setOf(job.shipId)) {
            // Each pass ends a section or uses up the block cap.
            while (job.sectionsDone < sections.count && blocksLeft > 0) {
                if (fillSection(level, job, harvest, sections)) {
                    job.sectionsDone++
                    job.sectionCell = 0
                }
            }
        }
        if (VSCoreConfig.SERVER.sp.enableSplitting) ValkyrienSkiesMod.splitHandler.queueSplit(level, job.shipId)
        if (job.sectionsDone < sections.count) return false
        sendChunks(level, sections)
        releaseWatchers(level, job, chunks)
        return finish(level, data, job, harvest)
    }

    /**
     * LevelChunk.setBlockState, as in VS2's batch assembly: heightmaps, light, block entities, onPlace and VS2's mass and
     * collision hook, but no block packet. Resumes at [FragmentJob.sectionCell]; returns true when the section is full.
     */
    private fun fillSection(level: ServerLevel, job: FragmentJob, harvest: HarvestedFragment, sections: GridSections): Boolean {
        val grid = harvest.grid
        val index = job.sectionsDone
        val x0 = sections.firstX(index)
        val y0 = sections.firstY(index)
        val z0 = sections.firstZ(index)
        val width = sections.lastX(index) - x0 + 1
        val depth = sections.lastZ(index) - z0 + 1
        val size = width * depth * (sections.lastY(index) - y0 + 1)
        // targetChunksReady saw every target chunk loaded this tick.
        val chunk = checkNotNull(level.chunkSource.getChunkNow(sections.sectionX(index), sections.sectionZ(index)))
        while (job.sectionCell < size) {
            if (blocksLeft <= 0) return false
            val cell = job.sectionCell++
            val x = x0 + cell % width
            val z = z0 + (cell / width) % depth
            val y = y0 + cell / (width * depth)
            val state = harvest.states[grid.index(x - sections.minX, y - sections.minY, z - sections.minZ)] ?: continue
            blocksLeft--
            cursor.set(x, y, z)
            val old = chunk.setBlockState(cursor, state, false) ?: continue
            level.onBlockStateChange(cursor, old, chunk.getBlockState(cursor))
        }
        return true
    }

    /**
     * Tickets the shipyard chunks of the fill until the job ends; true once all are loaded. A sync getChunk here stalled
     * the tick, and a ticket dropped after the fill let a far unit unload the house before its Name Eater spawned.
     */
    private fun targetChunksReady(level: ServerLevel, job: FragmentJob, sections: GridSections): Boolean {
        if (job.targetTickets == null) {
            val held = LongArrayList()
            forEachTargetChunk(sections) { pos ->
                level.chunkSource.addRegionTicket(TICKET, pos, 0, pos)
                held.add(pos.toLong())
            }
            job.targetTickets = held.toLongArray()
        }
        var ready = true
        forEachTargetChunk(sections) { pos -> if (level.chunkSource.getChunkNow(pos.x, pos.z) == null) ready = false }
        return ready
    }

    private fun releaseTargetTickets(level: ServerLevel, job: FragmentJob) {
        val held = job.targetTickets ?: return
        job.targetTickets = null
        for (c in held) {
            val pos = ChunkPos(c)
            level.chunkSource.removeRegionTicket(TICKET, pos, 0, pos)
        }
    }

    private inline fun forEachTargetChunk(sections: GridSections, action: (ChunkPos) -> Unit) {
        for (cz in sections.firstChunkZ..sections.lastChunkZ) {
            for (cx in sections.firstChunkX..sections.lastChunkX) action(ChunkPos(cx, cz))
        }
    }

    private fun stalledChunks(sections: GridSections): List<Vector2i> {
        val chunks = ArrayList<Vector2i>()
        for (cz in sections.firstChunkZ..sections.lastChunkZ) {
            for (cx in sections.firstChunkX..sections.lastChunkX) chunks.add(Vector2i(cx, cz))
        }
        return chunks
    }

    // VS2's batch-assembly guard: the client holds packets for these chunks until the restart. A player who enters
    // the level after the fill starts gets the stop on the next fill tick.
    private fun stallNewWatchers(level: ServerLevel, job: FragmentJob, chunks: List<Vector2i>) {
        for (player in level.players()) {
            if (job.stalledPlayers.add(player.uuid)) vsCore.simplePacketNetworking.sendStopChunkUpdates(chunks, player.playerWrapper)
        }
    }

    /** After the whole-chunk send, so the held packets end with the full chunks. Any dimension: a stall outlives a dimension change. */
    private fun releaseWatchers(level: ServerLevel, job: FragmentJob, chunks: List<Vector2i>) {
        for (id in job.stalledPlayers) {
            val player = level.server.playerList.getPlayer(id) ?: continue
            vsCore.simplePacketNetworking.sendRestartChunkUpdates(chunks, player.playerWrapper)
        }
        job.stalledPlayers.clear()
    }

    /** One whole-chunk send, like a generated chunk; it replaces any copy that a watcher got while the fill ran. */
    private fun sendChunks(level: ServerLevel, sections: GridSections) {
        val chunkMap = level.chunkSource.chunkMap
        for (cz in sections.firstChunkZ..sections.lastChunkZ) {
            for (cx in sections.firstChunkX..sections.lastChunkX) {
                val chunk = level.chunkSource.getChunkNow(cx, cz) ?: continue
                // VS2 adds the ship's watchers to getPlayers for shipyard chunks.
                val players = chunkMap.getPlayers(chunk.pos, false)
                if (players.isEmpty()) continue
                val packet = ClientboundLevelChunkWithLightPacket(chunk, level.lightEngine, null, null)
                for (player in players) player.connection.send(packet)
            }
        }
    }

    private fun createShip(level: ServerLevel, job: FragmentJob): Boolean {
        val ship = try {
            level.shipObjectWorld.createNewShipAtBlock(Vector3i(job.site.x, job.site.y, job.site.z), false, 1.0, level.dimensionId)
        } catch (e: RuntimeException) {
            LOG.warn("Ygann fragment: ship creation failed at {} {} {}", job.site.x, job.site.y, job.site.z, e)
            return false
        }
        // Static until the concretions are welded, or it falls while it fills.
        staticDebug("YgannFragments.createShip", ship.id, true, level, ship.chunkClaimDimension) // STATIC-DEBUG: strip
        ship.isStatic = true
        val inShip = ship.transform.positionInShip
        job.shipId = ship.id
        job.baseX = Math.floor(inShip.x()).toInt()
        job.baseY = Math.floor(inShip.y()).toInt()
        job.baseZ = Math.floor(inShip.z()).toInt()
        return true
    }

    /** Puts the ship at its site and lodges the concretions and chain anchors. Returns true when the job is dropped. */
    private fun finish(level: ServerLevel, data: YgannFragmentData, job: FragmentJob, harvest: HarvestedFragment): Boolean {
        job.harvest = null
        val ship = level.shipObjectWorld.allShips.getById(job.shipId) ?: return true
        val siteCentre = Vector3d(job.site.x + 0.5, job.site.y + 0.5, job.site.z + 0.5)
        val shipCentre = Vector3d(job.baseX + 0.5, job.baseY + 0.5, job.baseZ + 0.5)
        // The temple keeps the template's axes, so its north land and clear south face the world's north and south.
        val yaw = Quaterniond().rotationY(if (job.site.kind == SiteKind.TEMPLE) 0.0 else fragmentYaw(job.site.seed))
        val newPos = fragmentTeleportPos(siteCentre, shipCentre, ship.transform.positionInShip, yaw, Vector3d())
        val teleport = vsCore.newShipTeleportData(
            newPos = newPos, newRot = yaw, newDimension = level.dimensionId, newPosInShip = shipCentre,
        )
        vsCore.teleportShip(level.shipObjectWorld as ServerShipWorld, ship, teleport)
        val spots = placedConcretionSpots(level, job, harvest)
        val grid = harvest.grid
        val ids = ArrayList<Long>(spots.size)
        var h = job.site.seed
        for (spot in spots) {
            val cell = spot.cell
            // On the host's outer face: half in the block, half in the air.
            val inShip = Vector3d(
                job.baseX + grid.xOf(cell) - harvest.centreX + 0.5 + 0.5 * spot.outX,
                job.baseY + grid.yOf(cell) - harvest.centreY + 0.5 + 0.5 * spot.outY,
                job.baseZ + grid.zOf(cell) - harvest.centreZ + 0.5 + 0.5 * spot.outZ,
            )
            h = mix64(h)
            val turn = uniformRotation(unitOf(h), unitOf(mix64(h)), unitOf(mix64(mix64(h))), Quaterniond())
            val world = Vector3d(inShip).sub(shipCentre).rotate(yaw).add(siteCentre)
            val worldTurn = Quaterniond(yaw).mul(turn)
            MundaneConcretions.spawnInShip(level, job.shipId, inShip, turn, world, worldTurn, anyHost = true, unitKey = job.unitKey)
                ?.let(ids::add)
        }
        job.concretionIds = ids.toLongArray()
        val home = homeOf(job.site)
        val origin = harvest.templateOrigin
        if (home != null && origin != null) {
            // The template sits axis-aligned in the shipyard; the seat yaw is the ship's, so no turn is needed here.
            job.homeCell = BlockPos.asLong(
                job.baseX + origin.x + home.x - harvest.centreX,
                job.baseY + origin.y + home.y - harvest.centreY,
                job.baseZ + origin.z + home.z - harvest.centreZ,
            )
            if (job.site.kind == SiteKind.TEMPLE) {
                data.villages.get(job.site.village)?.let {
                    it.templeCell = BlockPos.of(job.homeCell)
                    data.setDirty()
                }
            }
        }
        if (job.site.village == 0L) {
            placeAnchors(level, data, job, harvest, yaw, shipCentre, siteCentre) { toward ->
                harvest.grid.pickAnchorSpot(toward, harvest.concretionSpots, harvest::isAnchorHost)?.let { DeckAnchor(it, null) }
            }
        } else {
            placeVillageAnchors(level, data, job, harvest, yaw, shipCentre, siteCentre)
        }
        job.waitTicks = 0
        job.stage = FragmentStage.WELDING
        return false
    }

    /**
     * The harvest spots checked against the blocks now in the shipyard: a spot whose host is not solid, or whose face
     * is blocked, moves to the nearest good outer-face spot, or is dropped. A lump never spawns in the air.
     */
    private fun placedConcretionSpots(level: ServerLevel, job: FragmentJob, harvest: HarvestedFragment): List<ConcretionSpot> {
        val grid = harvest.grid
        val probe = MundaneConcretions.hostProbe(level, anyHost = true)
        val taken = HashSet<Int>()
        val isSpot = { cell: Int, outX: Int, outY: Int, outZ: Int ->
            val x = job.baseX + grid.xOf(cell) - harvest.centreX
            val y = job.baseY + grid.yOf(cell) - harvest.centreY
            val z = job.baseZ + grid.zOf(cell) - harvest.centreZ
            cell !in taken && isFragmentHost(grid, harvest.states, cell) &&
                probe.test(x, y, z) && !probe.test(x + outX, y + outY, z + outZ)
        }
        var outside: BooleanArray? = null
        val spots = ArrayList<ConcretionSpot>(harvest.concretionSpots.size)
        var moved = 0
        var dropped = 0
        for (spot in harvest.concretionSpots) {
            val good = if (isSpot(spot.cell, spot.outX, spot.outY, spot.outZ)) {
                spot
            } else {
                val air = outside ?: grid.outsideAir().also { outside = it }
                grid.nearestConcretionSpot(spot.cell, air, isSpot)?.also { moved++ }
            }
            if (good == null) {
                dropped++
                continue
            }
            taken.add(good.cell)
            spots.add(good)
        }
        if (moved + dropped > 0) LOG.info("Ygann fragment {}: {} concretion spots moved, {} dropped (no solid host)", job.shipId, moved, dropped)
        return spots
    }

    /** Lets the ship move once every concretion holds it. Only loaded ticks count toward the cap. */
    private fun weld(level: ServerLevel, data: YgannFragmentData, job: FragmentJob): Boolean {
        val world = level.shipObjectWorld
        if (world.allShips.getById(job.shipId) == null) return true
        if (world.loadedShips.getById(job.shipId) == null) return false
        // After a load the index of concretions comes later than the ship, so a live body not yet indexed still waits.
        val welded = job.concretionIds.all { id ->
            val data = MundaneConcretions.get(level, id)
            if (data == null) world.allBodies.getById(id) == null else data.free || data.jointId != null
        }
        if (!welded && ++job.waitTicks <= WELD_CAP_TICKS) return false
        return release(level, data, job)
    }

    /** The hand-off: from here BodyUnits alone sets the ship's static flag, and frees it while the unit is ACTIVE. */
    private fun release(level: ServerLevel, data: YgannFragmentData, job: FragmentJob): Boolean {
        releaseTargetTickets(level, job)
        if (level.shipObjectWorld.allShips.getById(job.shipId) == null) return true
        if (job.homeCell != NO_HOME && level.spawnNameEater(job.shipId, BlockPos.of(job.homeCell)) == null) {
            LOG.warn("Ygann village {} {}: no Name Eater spawned on ship {}", job.site.kind, job.site.seed, job.shipId)
        }
        level.bodyUnits.joinShip(job.unitKey, job.shipId, ownStatic = false)
        data.unitShips.put(job.shipId, job.unitKey)
        data.villages.get(job.site.village)?.ships?.put(job.site.seed, job.shipId)
        data.setDirty()
        return true
    }

    private fun lampMass(): Double =
        BlockStateInfo.get(EKBlocks.CREPUSCULIGHT.get().defaultBlockState())?.first ?: DEFAULT_LAMP_MASS

    /**
     * Village chains take the regular anchor, but at deck level so a walker steps from the deck onto the chain. The
     * deck is the floor under the member's Name Eater home; without a deck spot the regular spot is used.
     */
    @Suppress("LongParameterList") // The pose of the ship that finish just set.
    private fun placeVillageAnchors(
        level: ServerLevel, data: YgannFragmentData, job: FragmentJob, harvest: HarvestedFragment,
        yaw: Quaterniondc, shipCentre: Vector3dc, siteCentre: Vector3dc,
    ) {
        val grid = harvest.grid
        val deckRow = deckRowOf(job, harvest)
        val free = if (deckRow == null) {
            mutableListOf<DeckAnchor>()
        } else {
            grid.deckAnchorSpots(deckRow, harvest.concretionSpots, harvest::isAnchorHost) { i ->
                harvest.states[i]?.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)?.isEmpty ?: true
            }.toMutableList()
        }
        placeAnchors(level, data, job, harvest, yaw, shipCentre, siteCentre) { toward ->
            val deck = pickDeckAnchor(free, toward)
                ?: harvest.grid.pickAnchorSpot(toward, harvest.concretionSpots, harvest::isAnchorHost)?.let { DeckAnchor(it, null) }
            deck?.also { free.use(it.spot) }
        }
        val record = data.villages.get(job.site.village) ?: return
        record.anchors.put(job.shipId, free.mapTo(ArrayList(free.size)) { d ->
            val at = harvest.toShipyard(job, BlockPos(d.spot.x, d.spot.y, d.spot.z))
            DeckAnchor(AnchorSpot(at.x, at.y, at.z, d.spot.out), d.step?.let { harvest.toShipyard(job, it) })
        })
    }



    private fun HarvestedFragment.toShipyard(job: FragmentJob, cell: BlockPos): BlockPos =
        BlockPos(job.baseX + cell.x - centreX, job.baseY + cell.y - centreY, job.baseZ + cell.z - centreZ)

    /** Grid row of the floor under the member's Name Eater home: the house pad or the chapel floor. */
    private fun deckRowOf(job: FragmentJob, harvest: HarvestedFragment): Int? {
        val origin = harvest.templateOrigin ?: return null
        val home = homeOf(job.site) ?: return null
        return origin.y + home.y - 1
    }

    /** Template cell where a village member's Name Eater stands. */
    private fun homeOf(site: FragmentSite): BlockPos? = when (site.kind) {
        SiteKind.HOUSE -> NameEaterVillageStructure.houseVariant(site.variant).home
        SiteKind.TEMPLE -> TempleSource.TEMPLE_HOME
        SiteKind.OBELISK, SiteKind.PAGODA, SiteKind.PLAIN -> null
    }

    /** Rejoins each welded fragment ship after a load; a deleted ship, or one that jumped away, leaves the list. */
    private fun joinUnitShips(level: ServerLevel, data: YgannFragmentData) {
        val ships = level.shipObjectWorld.allShips
        val units = level.bodyUnits
        val dimension = level.dimensionId
        var gone = 0
        val it = data.unitShips.long2ObjectEntrySet().iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (ships.getById(entry.longKey)?.chunkClaimDimension != dimension) {
                it.remove()
                data.setDirty()
                gone++
                continue
            }
            units.joinShip(entry.value, entry.longKey, ownStatic = false)
        }
        LOG.info("Ygann fragments after load: {} ships rejoined their units, {} deleted or gone ships dropped", data.unitShips.size, gone)
    }

    private fun unitActive(level: ServerLevel, shipId: Long): Boolean {
        val key = level.bodyUnits.unitOfShip(shipId) ?: return false
        return level.bodyUnits.stateOf(key) == UnitState.ACTIVE
    }

    /**
     * One anchor on this fragment for each of its pairs, on the outer face that looks toward the partner site.
     * No anchor goes on when the chain would pass the link cap; a placed partner anchor then comes off too.
     */
    @Suppress("LongParameterList") // The pose of the ship that finish just set.
    private fun placeAnchors(
        level: ServerLevel, data: YgannFragmentData, job: FragmentJob, harvest: HarvestedFragment,
        yaw: Quaterniondc, shipCentre: Vector3dc, siteCentre: Vector3dc, pick: (Vector3dc) -> DeckAnchor?,
    ) {
        for (pair in data.pairs) {
            if (pair.strip || pair.late) continue
            val end = pair.endOf(job.site.seed) ?: continue
            val partner = pair.otherOf(end)
            val other = partner.site
            // The ship turns by yaw from shipyard to world, so the inverse turn gives the partner in shipyard axes.
            val toward = yaw.transformInverse(
                Vector3d((other.x - job.site.x).toDouble(), (other.y - job.site.y).toDouble(), (other.z - job.site.z).toDouble()),
            )
            if (toward.lengthSquared() == 0.0) continue
            toward.normalize()
            val deck = pick(toward)
            if (deck == null) {
                LOG.warn("Ygann fragment at {} {} {}: no outer face for a chain anchor", job.site.x, job.site.y, job.site.z)
                continue
            }
            val spot = deck.spot
            val pos = BlockPos(job.baseX + spot.x - harvest.centreX, job.baseY + spot.y - harvest.centreY, job.baseZ + spot.z - harvest.centreZ)
            val world = Vector3d(pos.x + 0.5, pos.y + 0.5, pos.z + 0.5).sub(shipCentre).rotate(yaw).add(siteCentre)
            if (tooLong(level, world, partner)) {
                LOG.info("Ygann fragment chain at {} would pass {} links; no anchors", world, GREAT_CHAIN_MAX_LINKS)
                pair.strip = true
                continue
            }
            level.setBlock(pos, greatChainAnchorState(spot.out, toward), PLACE_FLAGS)
            end.shipId = job.shipId
            end.anchor = pos
            end.stepOff = deck.step?.let { harvest.toShipyard(job, it) }
            end.anchorWorld.set(world)
        }
    }

    /** Exact against a placed partner anchor; before that, against the nearest that any partner block can be. */
    private fun tooLong(level: ServerLevel, world: Vector3dc, partner: FragmentEnd): Boolean {
        if (partner.anchor != null) return fragmentChainTooLong(world.distance(worldPos(level, partner) ?: partner.anchorWorld))
        val site = partner.site
        val centre = Vector3d(site.x + 0.5, site.y + 0.5, site.z + 0.5)
        // Close sites make the bound negative: the partner may then reach this anchor.
        return fragmentChainTooLong((world.distance(centre) - fragmentReach(site)).coerceAtLeast(0.0))
    }

    private enum class EndState { READY, WAITING, GONE }

    /** A fragment is ready once its job is over: the ship is dynamic, or the job dropped it. */
    private fun endState(level: ServerLevel, data: YgannFragmentData, end: FragmentEnd): EndState {
        if (data.jobs.any { it.site.seed == end.site.seed }) return EndState.WAITING
        val pos = end.anchor ?: return EndState.GONE
        val world = level.shipObjectWorld
        if (world.allShips.getById(end.shipId) == null) return EndState.GONE
        if (world.loadedShips.getById(end.shipId) == null) return EndState.WAITING
        if (!level.hasChunk(pos.x shr 4, pos.z shr 4)) return EndState.WAITING
        return if (level.getBlockState(pos).`is`(EKBlocks.GREAT_CHAIN_ANCHOR.get())) EndState.READY else EndState.GONE
    }

    /** Lays the chain of each pair whose two fragments are built and loaded, through the same link path as a player. */
    private fun tickPairs(level: ServerLevel, data: YgannFragmentData) {
        var links = LINKS_PER_CHECK
        val broken = LongOpenHashSet()
        val pairs = data.pairs.iterator()
        while (pairs.hasNext() && links > 0) {
            val pair = pairs.next()
            if (pair.laid) continue
            if (!pair.strip && pair.late && (pair.a.anchor == null || pair.b.anchor == null)) {
                when (VillageLinks.placeLateAnchors(level, data, pair)) {
                    VillageLinks.Late.WAIT -> continue
                    VillageLinks.Late.FAIL -> pair.strip = true
                    VillageLinks.Late.DONE -> Unit
                }
            }
            if (!pair.strip) {
                val a = endState(level, data, pair.a)
                val b = endState(level, data, pair.b)
                if (a == EndState.GONE || b == EndState.GONE) {
                    pair.strip = true
                } else {
                    if (a == EndState.WAITING || b == EndState.WAITING || !spanLoaded(level, pair.a, pair.b)) continue
                    // A lay on a waking cluster would start its links on static ships; it waits for ACTIVE.
                    if (!unitActive(level, pair.a.shipId) || !unitActive(level, pair.b.shipId)) continue
                    val posA = checkNotNull(pair.a.anchor)
                    val posB = checkNotNull(pair.b.anchor)
                    links--
                    val outcome = GreatChains.link(level, posA, posB, Int.MAX_VALUE, FRAGMENT_CHAIN_SLACK, hang = true)
                    if (outcome.failure != null && pair.village != 0L && pair.reanchors < VILLAGE_REANCHORS) {
                        // Other cells on each deck may see the partner past the walls or rock that block these.
                        LOG.info("Ygann village chain {} to {} not laid ({}); new anchor cells, try {}", posA, posB, outcome.failure, pair.reanchors + 1)
                        stripEnd(level, data, pair, pair.a)
                        stripEnd(level, data, pair, pair.b)
                        pair.reanchors++
                        pair.late = true
                    } else if (outcome.failure != null) {
                        LOG.warn("Ygann fragment chain {} to {} not laid: {}", posA, posB, outcome.failure)
                        pair.strip = true
                    } else {
                        if (pair.lamps > 0) hangLamps(level, pair, posA, posB)
                        // A village keeps its laid chains in the list; its Name Eaters read the step-off cells there.
                        if (pair.village != 0L) pair.laid = true
                    }
                }
                data.setDirty()
                if (pair.laid) continue
            }
            if (pair.strip && !(stripEnd(level, data, pair, pair.a) && stripEnd(level, data, pair, pair.b))) continue
            if (pair.strip && pair.village != 0L) {
                data.villages.get(pair.village)?.refused?.add(villageEdgeKey(pair.a.site.seed, pair.b.site.seed))
                broken.add(pair.village)
            }
            pairs.remove()
            data.setDirty()
        }
        for (village in broken) VillageLinks.relink(level, data, village)
    }

    /** Lamps on a village chain just laid. VS makes its nodes on a later physics tick, so the hang waits for them. */
    private fun hangLamps(level: ServerLevel, pair: FragmentPair, posA: BlockPos, posB: BlockPos) {
        val (chainId, _) = GreatChainNative.chainBetween(level, posA, posB) ?: return
        val unitKey = level.bodyUnits.unitOfShip(pair.a.shipId) ?: return
        lampWaits.add(LampWait(chainId, pair.lamps, unitKey, level.gameTime + LAMP_WAIT_TICKS))
    }

    /** Hangs the lamps of each waiting chain that VS has made, through the player hang path, spread on its real links. */
    private fun hangWaitingLamps(level: ServerLevel) {
        val waits = lampWaits.iterator()
        while (waits.hasNext()) {
            val wait = waits.next()
            val status = GreatChainNative.liveChain(level, wait.chainId)?.status
            if (status == null || status.lifecycle != ChainLifecycle.ACTIVE || status.nodeCount < 2) {
                if (!GreatChainNative.hasRecord(level, wait.chainId)) {
                    waits.remove()
                } else if (level.gameTime > wait.deadline) {
                    LOG.warn("Ygann village chain {}: no lamps, VS did not make the chain", wait.chainId)
                    waits.remove()
                }
                continue
            }
            waits.remove()
            for (link in lampLinks(wait.lamps, status.nodeCount - 1)) {
                val hung = CrepusculightHang.hangOn(level, wait.chainId, link) { lampShip ->
                    level.bodyUnits.joinShip(wait.unitKey, lampShip, ownStatic = false)
                    YgannFragmentData.get(level).apply {
                        unitShips.put(lampShip, wait.unitKey)
                        setDirty()
                    }
                }
                if (!hung) LOG.warn("Ygann village chain {}: no lamp on link {}", wait.chainId, link)
            }
            // Each lamp is a new ship; one chain's lamps a tick spreads the cost over the ticks.
            return
        }
    }

    /**
     * Takes the worldgen anchor of [end] off without drops, once its ship and chunk are loaded. True when nothing is
     * left to take. An anchor that a chain or another pair uses stays.
     */
    private fun stripEnd(level: ServerLevel, data: YgannFragmentData, pair: FragmentPair, end: FragmentEnd): Boolean {
        val pos = end.anchor ?: return true
        val world = level.shipObjectWorld
        if (world.allShips.getById(end.shipId) != null) {
            if (world.loadedShips.getById(end.shipId) == null || !level.hasChunk(pos.x shr 4, pos.z shr 4)) return false
            val shared = GreatChains.holdsAnchor(level, pos) || data.pairs.any { other ->
                other !== pair && !other.strip && (other.a.sameAnchor(end) || other.b.sameAnchor(end))
            }
            if (!shared && level.getBlockState(pos).`is`(EKBlocks.GREAT_CHAIN_ANCHOR.get())) {
                level.setBlock(pos, Blocks.AIR.defaultBlockState(), PLACE_FLAGS)
            }
        }
        end.anchor = null
        return true
    }

    private fun FragmentEnd.sameAnchor(other: FragmentEnd): Boolean = shipId == other.shipId && anchor == other.anchor

    /** Drops a laid chain once a ship is deleted or a loaded anchor is gone; a broken chain with both anchors stays. */
    /** The link test counts an unloaded world cell as full, so every chunk between the anchors must be there. */
    private fun spanLoaded(level: ServerLevel, a: FragmentEnd, b: FragmentEnd): Boolean {
        val pa = worldPos(level, a) ?: return false
        val pb = worldPos(level, b) ?: return false
        val minX = (Math.floor(minOf(pa.x, pb.x)).toInt() shr 4) - 1
        val maxX = (Math.floor(maxOf(pa.x, pb.x)).toInt() shr 4) + 1
        val minZ = (Math.floor(minOf(pa.z, pb.z)).toInt() shr 4) - 1
        val maxZ = (Math.floor(maxOf(pa.z, pb.z)).toInt() shr 4) + 1
        for (x in minX..maxX) for (z in minZ..maxZ) if (!level.hasChunk(x, z)) return false
        return true
    }

    private fun worldPos(level: ServerLevel, end: FragmentEnd): Vector3d? {
        val pos = end.anchor ?: return null
        val ship = level.shipObjectWorld.loadedShips.getById(end.shipId) ?: return null
        return ship.transform.shipToWorld.transformPosition(Vector3d(pos.x + 0.5, pos.y + 0.5, pos.z + 0.5))
    }
}
