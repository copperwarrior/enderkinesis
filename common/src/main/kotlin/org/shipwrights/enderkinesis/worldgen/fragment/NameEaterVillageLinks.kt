package org.shipwrights.enderkinesis.worldgen.fragment

import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import kotlin.math.abs
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import net.minecraft.nbt.Tag
import net.minecraft.server.level.ServerLevel
import org.joml.Vector3d
import org.joml.Vector3dc
import org.shipwrights.enderkinesis.body.NO_SHIP
import org.valkyrienskies.core.api.ships.ServerShip
import org.valkyrienskies.mod.common.shipObjectWorld

/** Rows above and below a member's deck that may take a chain; the temple's tower crown stays bare. */
const val DECK_BAND = 4

/** Clear cells above a step-off floor: the Name Eater is 2.4 blocks tall. */
const val DECK_HEADROOM = 3

/** An anchor spot and, at deck level, the floor cell above its host where a walker steps onto the chain. */
class DeckAnchor(val spot: AnchorSpot, val step: BlockPos?)

/** One village: its members, their ships once welded, the free ancrite anchor spots of each ship, and refused edges. */
class VillageRecord(val id: Long, val sites: List<FragmentSite>) {
    val ships = Long2LongOpenHashMap().apply { defaultReturnValue(NO_SHIP) }

    /** Ship id → deck anchor spots in shipyard blocks that no chain uses yet, for edges made later. */
    val anchors = Long2ObjectOpenHashMap<MutableList<DeckAnchor>>()
    val refused = LongOpenHashSet()

    /** The chapel Name Eater's floor cell in the temple ship's shipyard, where the villagers pray; null before it is built. */
    var templeCell: BlockPos? = null

    /** Ship [shipId] is deleted: an edge to it fails, as for a member that was never built. */
    fun forgetShip(shipId: Long) {
        ships.values.removeIf { it == shipId }
        anchors.remove(shipId)
    }

    fun save(): CompoundTag = CompoundTag().apply {
        putLong("Id", this@VillageRecord.id)
        templeCell?.let { putLong("TempleCell", it.asLong()) }
        put("Sites", ListTag().apply { for (s in sites) add(s.save()) })
        putLongArray("ShipSeeds", ships.keys.toLongArray())
        putLongArray("ShipIds", ships.keys.toLongArray().map { ships.get(it) }.toLongArray())
        put("Anchors", ListTag().apply {
            for (entry in anchors.long2ObjectEntrySet()) {
                add(CompoundTag().apply {
                    putLong("Ship", entry.longKey)
                    putLongArray("Pos", entry.value.map { BlockPos.asLong(it.spot.x, it.spot.y, it.spot.z) }.toLongArray())
                    putIntArray("Out", entry.value.map { it.spot.out.ordinal }.toIntArray())
                    putLongArray("Step", entry.value.map { it.step?.asLong() ?: NO_STEP }.toLongArray())
                })
            }
        })
        putLongArray("Refused", refused.toLongArray())
    }

    companion object {
        fun load(tag: CompoundTag): VillageRecord {
            val sites = tag.getList("Sites", Tag.TAG_COMPOUND.toInt()).map { FragmentSite.load(it as CompoundTag) }
            val out = VillageRecord(tag.getLong("Id"), sites)
            val seeds = tag.getLongArray("ShipSeeds")
            val ids = tag.getLongArray("ShipIds")
            for (i in 0 until minOf(seeds.size, ids.size)) out.ships.put(seeds[i], ids[i])
            for (node in tag.getList("Anchors", Tag.TAG_COMPOUND.toInt())) {
                val entry = node as CompoundTag
                val pos = entry.getLongArray("Pos")
                val faces = entry.getIntArray("Out")
                val steps = entry.getLongArray("Step")
                val spots = ArrayList<DeckAnchor>(pos.size)
                for (i in 0 until minOf(pos.size, faces.size, steps.size)) {
                    val face = Direction.entries.getOrNull(faces[i]) ?: continue
                    val spot = AnchorSpot(BlockPos.getX(pos[i]), BlockPos.getY(pos[i]), BlockPos.getZ(pos[i]), face)
                    spots.add(DeckAnchor(spot, if (steps[i] == NO_STEP) null else BlockPos.of(steps[i])))
                }
                out.anchors.put(entry.getLong("Ship"), spots)
            }
            for (key in tag.getLongArray("Refused")) out.refused.add(key)
            if (tag.contains("TempleCell")) out.templeCell = BlockPos.of(tag.getLong("TempleCell"))
            return out
        }
    }
}

private const val NO_STEP = Long.MIN_VALUE

/** Host block of an anchor spot: the cell behind it. */
fun AnchorSpot.host(): BlockPos = BlockPos(x - out.stepX, y - out.stepY, z - out.stepZ)

/**
 * Deck anchors: wall spots on the outer side face of a host whose top is the walk surface, within [DECK_BAND] rows of
 * [deckRow]. The chain leaves at foot height; the floor cell above the host and [DECK_HEADROOM] - 1 cells over it are
 * [isClear]. As [pickAnchorSpot]: the way ahead is clear to the grid edge and the spot keeps off the concretions.
 */
fun FragmentGrid.deckAnchorSpots(
    deckRow: Int, avoid: List<ConcretionSpot>, isHost: (Int, Direction) -> Boolean, isClear: (Int) -> Boolean,
): List<DeckAnchor> {
    val outside = outsideAir()
    val clearAt = { x: Int, y: Int, z: Int -> !inside(x, y, z) || isClear(index(x, y, z)) }
    val out = ArrayList<DeckAnchor>()
    for (i in cells.indices) {
        val y = yOf(i)
        if (abs(y - deckRow) > DECK_BAND || cells[i] == CELL_EMPTY) continue
        val hx = xOf(i)
        val hz = zOf(i)
        if ((1..DECK_HEADROOM).any { !clearAt(hx, y + it, hz) }) continue
        for (face in Direction.Plane.HORIZONTAL) {
            val x = hx + face.stepX
            val z = hz + face.stepZ
            if (!isOutside(outside, x, y, z) || !isHost(i, face)) continue
            if (!clearAhead(x, y, z, face) || nearConcretion(avoid, x, y, z)) continue
            out.add(DeckAnchor(AnchorSpot(x, y, z, face), BlockPos(hx, y + 1, hz)))
        }
    }
    return out
}

/** As [pickAnchorSpot]: the faces that look most along [toward] go first, then the spot furthest along [toward]. */
fun pickDeckAnchor(candidates: List<DeckAnchor>, toward: Vector3dc): DeckAnchor? {
    val faces = Direction.Plane.HORIZONTAL.sortedByDescending { it.stepX * toward.x() + it.stepZ * toward.z() }
    for (face in faces) {
        var best: DeckAnchor? = null
        var bestScore = Double.NEGATIVE_INFINITY
        for (c in candidates) {
            if (c.spot.out != face) continue
            val score = c.spot.x * toward.x() + c.spot.y * toward.y() + c.spot.z * toward.z()
            if (score > bestScore) {
                bestScore = score
                best = c
            }
        }
        if (best != null) return best
    }
    return null
}

/** One chain on each anchor spot: a used spot leaves the list with every other host that shares its cell. */
fun MutableList<DeckAnchor>.use(spot: AnchorSpot) {
    removeAll { it.spot.x == spot.x && it.spot.y == spot.y && it.spot.z == spot.z }
}

/** Server thread. Anchors for village edges added after their ships were built, and new edges when a member is lost. */
object VillageLinks {
    enum class Late { WAIT, FAIL, DONE }

    private fun siteShip(level: ServerLevel, data: YgannFragmentData, record: VillageRecord, end: FragmentEnd): Pair<Late, ServerShip?> {
        if (data.jobs.any { it.site.seed == end.site.seed }) return Late.WAIT to null
        val id = record.ships.get(end.site.seed)
        if (id == NO_SHIP || level.shipObjectWorld.allShips.getById(id) == null) return Late.FAIL to null
        val ship = level.shipObjectWorld.loadedShips.getById(id) ?: return Late.WAIT to null
        return Late.DONE to ship
    }

    private class LatePick(val end: FragmentEnd, val ship: ServerShip, val deck: DeckAnchor, val toward: Vector3dc) {
        val spot: AnchorSpot get() = deck.spot

        fun world(): Vector3d = ship.transform.shipToWorld.transformPosition(Vector3d(spot.x + 0.5, spot.y + 0.5, spot.z + 0.5))
    }

    private fun anchorWorld(ship: ServerShip, end: FragmentEnd): Vector3d? = end.anchor?.let { a ->
        ship.transform.shipToWorld.transformPosition(Vector3d(a.x + 0.5, a.y + 0.5, a.z + 0.5))
    }

    /** Puts both anchors of a late [pair] on; FAIL strips the pair and marks the edge refused. */
    fun placeLateAnchors(level: ServerLevel, data: YgannFragmentData, pair: FragmentPair): Late {
        val record = data.villages.get(pair.village) ?: return Late.FAIL
        val (stateA, shipA) = siteShip(level, data, record, pair.a)
        val (stateB, shipB) = siteShip(level, data, record, pair.b)
        if (stateA == Late.FAIL || stateB == Late.FAIL) return Late.FAIL
        if (shipA == null || shipB == null) return Late.WAIT
        val picks = ArrayList<LatePick>(2)
        for ((end, ship, other) in listOf(Triple(pair.a, shipA, shipB), Triple(pair.b, shipB, shipA))) {
            if (end.anchor != null) continue
            val toward = Vector3d(other.transform.positionInWorld).sub(ship.transform.positionInWorld)
            if (toward.lengthSquared() == 0.0) return Late.FAIL
            ship.transform.shipToWorldRotation.transformInverse(toward.normalize())
            val free = record.anchors.get(ship.id)?.filter { deck ->
                val pos = BlockPos(deck.spot.x, deck.spot.y, deck.spot.z)
                if (!level.hasChunk(pos.x shr 4, pos.z shr 4)) return Late.WAIT
                level.getBlockState(pos).isAir && !level.getBlockState(deck.spot.host()).isAir
            }.orEmpty()
            val deck = pickDeckAnchor(free, toward) ?: return Late.FAIL
            picks.add(LatePick(end, ship, deck, toward))
        }
        val endA = picks.firstOrNull { it.end === pair.a }?.world() ?: anchorWorld(shipA, pair.a) ?: return Late.FAIL
        val endB = picks.firstOrNull { it.end === pair.b }?.world() ?: anchorWorld(shipB, pair.b) ?: return Late.FAIL
        if (fragmentChainTooLong(endA.distance(endB))) return Late.FAIL
        for (pick in picks) {
            val pos = BlockPos(pick.spot.x, pick.spot.y, pick.spot.z)
            level.setBlock(pos, greatChainAnchorState(pick.spot.out, pick.toward), YgannFragments.PLACE_FLAGS)
            record.anchors.get(pick.ship.id)?.use(pick.spot)
            pick.end.shipId = pick.ship.id
            pick.end.anchor = pos
            pick.end.stepOff = pick.deck.step
            pick.end.anchorWorld.set(pick.world())
        }
        data.setDirty()
        return Late.DONE
    }

    /** Adds late edges until the living members of [villageId] hang together again, or no edge fits. */
    fun relink(level: ServerLevel, data: YgannFragmentData, villageId: Long) {
        val record = data.villages.get(villageId) ?: return
        val ships = level.shipObjectWorld.allShips
        val alive = record.sites.filter { s ->
            data.jobs.any { it.site.seed == s.seed } || record.ships.get(s.seed).let { it != NO_SHIP && ships.getById(it) != null }
        }
        val edges = data.pairs.filter { !it.strip && it.village == villageId }.map { longArrayOf(it.a.site.seed, it.b.site.seed) }
        val added = relinkEdges(alive, edges, record.refused)
        for (e in added) data.pairs.add(FragmentPair(FragmentEnd(alive[e[0]]), FragmentEnd(alive[e[1]])).apply { late = true })
        if (added.isNotEmpty()) data.setDirty()
    }
}
