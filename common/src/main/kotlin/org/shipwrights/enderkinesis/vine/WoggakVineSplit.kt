package org.shipwrights.enderkinesis.vine

import dev.architectury.event.CompoundEventResult
import java.util.Collections
import java.util.IdentityHashMap
import net.minecraft.core.particles.BlockParticleOption
import net.minecraft.core.particles.ParticleTypes
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.sounds.SoundSource
import net.minecraft.world.InteractionHand
import net.minecraft.world.entity.player.Player
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.ShearsItem
import net.minecraft.world.level.ClipContext
import org.joml.Vector3d
import org.joml.Vector3dc
import org.shipwrights.enderkinesis.registry.EKBlocks
import org.shipwrights.enderkinesis.registry.EKSounds
import org.shipwrights.enderkinesis.util.pointVelocity
import org.valkyrienskies.core.api.chains.ChainEndpoint
import org.valkyrienskies.core.api.chains.ServerChain
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.shipObjectWorld
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal const val PICK_REACH = 5.0
/** Shorter pieces are dropped; VS rejects a link shorter than one particle diameter (0.2). */
private const val MIN_PIECE_LENGTH = 0.25
/**
 * m/s, for a vine of [REBUILD_SPEED_LENGTH] or shorter. A free fall of 32 blocks at 10 m/s² gives about 25 m/s,
 * so a node past twice that comes from a solver blow-up; a split would rebuild that energy into new chains.
 */
private const val MAX_REBUILD_SPEED = 50.0
/** Free-fall speed goes up with the square root of the fall, so a longer vine gets a limit in that ratio. */
private const val REBUILD_SPEED_LENGTH = 32.0
/** Half the drawn vine width plus a small margin, so the shears hit what the player sees. */
internal const val SHEAR_RADIUS = 0.2
/** A client aim older than this is not for the action that the server handles now; the aim packet comes just before it. */
private const val AIM_MAX_AGE_TICKS = 2L
/** Blocks of give in the aim checks: the server rope leads the drawn one by the client's frame delay. */
private const val AIM_SLACK = 1.0
private const val MAX_PUFFS = 64
private const val PUFF_STEP = 2

/**
 * Replaces [vine] with one vine for each unbroken run of links, with [cutLink] (or -1) counted as broken too. [cutLink]
 * and [moreCuts] are fine links (see [fineParts]), so a cut takes the same rope from a light vine.
 * The chain API has no call to cut a link, so this deletes the chain and makes new ones.
 * Each piece is laid along its deformed shape but at its rest length, so a stretched vine never makes a bigger one.
 * ChainCreateData takes one initial velocity, so a piece keeps the mean velocity of its nodes, not their spin.
 * Joints on a node move to the piece that holds that node; see [repointSplit]. Burn fronts move as [passBurns] says.
 * Returns true when the caller must drop [vine] from the list.
 */
@OptIn(GameTickOnly::class)
internal fun ServerLevel.splitWoggakVine(
    vine: WoggakVine, chain: ServerChain, fromBreak: Boolean, cutLink: Int = -1, moreCuts: IntArray? = null,
): Boolean {
    val status = chain.status
    val nodes = status.nodeCount
    if (nodes < 2) return false
    val parts = vine.parts
    val links = (nodes - 1) * parts
    var broken = fineBreaks(status.brokenLinks, parts)
    if (cutLink in 0 until links) broken = broken + cutLink
    moreCuts?.forEach { if (it in 0 until links) broken = broken + it }
    val runs = unbrokenRuns(links + 1, broken)
    if (runs.size == 1 && runs[0].first == 0 && runs[0].last == links) return false
    val chainNodes = DoubleArray(nodes * 3)
    if (chain.copyNodePositions(chainNodes) != nodes) return false
    val nodeSpeeds = nodeVelocities(chain, nodes)
    // The paid length: a reel that has not pulled its node in yet was already paid out in items.
    val restPerLink = (status.paidLength() / links).takeIf { it.isFinite() && it > 0 } ?: (vine.spacing / parts)
    val blownUp = blownUpReason(vine, chainNodes, nodeSpeeds, maxRebuildSpeed(restPerLink * links))
    if (!shipObjectWorld.deleteChain(vine.chain)) return false
    if (blownUp != null || nodeSpeeds == null) {
        LOG.warn("Woggak Vine {} was not split, and is removed: {}", vine.chain.value, blownUp)
        return true
    }
    val positions = fineNodes(vine, chainNodes, nodes)
    val velocities = if (parts == 1) nodeSpeeds else nodeSpeeds.toFine(nodes, parts)
    val pieces = ArrayList<SplitPiece>(runs.size)
    for (run in runs) {
        val start = if (run.first == 0) vine.start else null
        val end = if (run.last == links) vine.end else null
        val rest = restPerLink * (run.last - run.first)
        addPiece(positions, velocities, run, rest, start, end, fromBreak, vine.dropsOnFade, vine.spacing, width = vine.width)
            ?.let {
                it.thinning = woggakVines.thinningAt(vine, (run.first + parts - 1) / parts)
                pieces += splitPiece(run, it, rest)
            }
    }
    woggakVines.noteSplit(vine, pieces)
    if (vine.burns.isNotEmpty()) passBurns(vine, pieces, broken, positions)
    for (pair in woggakVines.repointSplit(vine.id, vine, pieces)) pair.restoreContacts(this)
    return true
}

/** The thinner steps of [vine] at [node], so a piece that starts there keeps its drawn width. Read it before [repointSplit]. */
internal fun WoggakVineData.thinningAt(vine: WoggakVine, node: Int): Int {
    if (vine.thinning == NO_THINNING) return NO_THINNING
    fun WoggakVineAnchor.isOnto(): Boolean = isJoined && point?.joint?.let { it.vine == vine.id && it.node < node } == true
    return vine.thinning + vines.sumOf { (if (it.start.isOnto()) 1 else 0) + (if (it.end.isOnto()) 1 else 0) }
}

/** Fine nodes [run] of a split vine are now [vine], whose chain has [links] links; both have [parts] fine links in a link. */
internal class SplitPiece(val run: IntRange, val vine: WoggakVine, val links: Int = run.last - run.first, private val parts: Int = 1) {
    private val runLinks = run.last - run.first

    /** True when this piece has the place of chain node [node] of the split vine. */
    fun holds(node: Int): Boolean = node * parts in run

    /** The chain node of [vine] nearest to chain node [node] of the split vine. */
    fun nodeOf(node: Int): Int = ((node * parts - run.first) * links.toDouble() / runLinks).roundToInt()

    /** The fine link of [vine] at the middle of fine link [link] of the split vine. */
    fun linkOf(link: Int): Int = ((link - run.first + 0.5) * links * parts / runLinks).toInt()
}

/** VS lays a light piece out again at its spacing, so its links are not those of its [run]. */
internal fun splitPiece(run: IntRange, vine: WoggakVine, rest: Double): SplitPiece =
    if (vine.parts == 1) SplitPiece(run, vine) else SplitPiece(run, vine, respacedLinks(rest, vine.spacing), vine.parts)

/**
 * After vine [oldId] is split into [pieces]: each joint on a node of it moves to the piece that holds that node. A joint on a node that no piece holds (a piece too short to keep) is lost,
 * and its end is released. Then the anchor walk decides which vines live. [old] is skipped while it is still listed.
 * Returns the pairs of the lost joints, so the caller gives their nodes the contacts back.
 */
internal fun WoggakVineData.repointSplit(oldId: Long, old: WoggakVine?, pieces: List<SplitPiece>): List<JointPair> {
    val lost = ArrayList<JointPair>()
    // A piece shares its end points, and so their joints, with [old]; each joint moves once.
    val moved = Collections.newSetFromMap(IdentityHashMap<VineJoint, Boolean>())
    fun repoint(owner: WoggakVine, anchor: WoggakVineAnchor) {
        if (anchor.released) return
        val joint = anchor.point?.joint ?: return
        if (joint.vine != oldId || !moved.add(joint)) return
        val piece = pieces.firstOrNull { it.holds(joint.node) }
        touch(owner)
        if (piece == null) {
            anchor.pair?.let(lost::add)
            anchor.pair = null
            anchor.released = true
            return
        }
        // The old pair holds node ids of the deleted chain; followJoint makes a new one.
        anchor.pair = null
        joint.vine = piece.vine.id
        joint.node = piece.nodeOf(joint.node)
        joint.home = piece.vine.home
    }
    for (vine in vines) {
        if (vine === old) continue
        repoint(vine, vine.start)
        repoint(vine, vine.end)
    }
    anchorsDirty = true
    jointsDirty = true
    setDirty()
    return lost
}

/** World velocities (x, y, z triples) of the nodes, NaN for a node not found; null when a velocity is not finite. */
@OptIn(GameTickOnly::class)
internal fun ServerLevel.nodeVelocities(chain: ServerChain, nodes: Int): DoubleArray? {
    val out = DoubleArray(nodes * 3) { Double.NaN }
    val ids = chain.nodeIds
    for (i in 0 until minOf(nodes, ids.size)) {
        val v = shipObjectWorld.allParticles.getById(ids[i])?.velocity ?: continue
        if (!v.isFinite) return null
        out[i * 3] = v.x(); out[i * 3 + 1] = v.y(); out[i * 3 + 2] = v.z()
    }
    return out
}

/**
 * Why the chain's state is not safe to rebuild from, or null when it is. Speed is measured against the anchor ships,
 * so a vine on a fast ship is not taken for a blow-up.
 */
private fun ServerLevel.blownUpReason(vine: WoggakVine, positions: DoubleArray, velocities: DoubleArray?, maxSpeed: Double): String? {
    if (positions.any { !it.isFinite() }) return "a node position is not finite"
    if (velocities == null) return "a node velocity is not finite"
    val start = carrierVelocity(vine.start)
    val end = carrierVelocity(vine.end)
    val nodes = velocities.size / 3
    val carrier = Vector3d()
    var fastest = 0.0
    for (i in 0 until nodes) {
        val k = i * 3
        if (velocities[k].isNaN()) continue
        carrier.set(start).lerp(end, i / (nodes - 1.0))
        fastest = maxOf(fastest, carrier.distance(velocities[k], velocities[k + 1], velocities[k + 2]))
    }
    return if (fastest > maxSpeed) "a node moves at %.1f m/s against its anchors".format(fastest) else null
}

private fun maxRebuildSpeed(restLength: Double): Double =
    MAX_REBUILD_SPEED * sqrt(maxOf(1.0, restLength / REBUILD_SPEED_LENGTH))

/**
 * One new vine over [run], at [restLength]; a piece shorter than [MIN_PIECE_LENGTH] is dropped. Null [velocities]
 * start the piece at rest. [fallbackHome] is the home when the piece's own home chunk is not loaded. [layAt] is the
 * link length of this chain only; the vine keeps [spacing].
 */
@Suppress("LongParameterList") // The run, its two ends, its flags and its id: one piece of a vine.
@OptIn(GameTickOnly::class)
internal fun ServerLevel.addPiece(
    positions: DoubleArray, velocities: DoubleArray?, run: IntRange, restLength: Double,
    start: WoggakVineAnchor?, end: WoggakVineAnchor?, fromBreak: Boolean, dropsOnFade: Boolean, spacing: Double,
    id: Long = newVineId(), fallbackHome: Long? = null, width: Double = VINE_WIDTH, layAt: Double = spacing,
): WoggakVine? {
    // VS refuses a link under one particle diameter.
    if (restLength < max(MIN_PIECE_LENGTH, 2 * vineParticleRadius(width))) return null
    val startAnchor = start.kept()
    val endAnchor = end.kept()
    val pivot = when {
        startAnchor.point != null -> FragmentPivot.FIRST
        endAnchor.point != null -> FragmentPivot.LAST
        else -> FragmentPivot.CENTROID
    }
    val path = restPath(positions, run, restLength, pivot) ?: return null
    val startHold = holdOf(startAnchor)
    val endHold = holdOf(endAnchor)
    // VS puts an attached end node on the anchor; the whole path moves with it, so no link starts stretched.
    when (pivot) {
        FragmentPivot.FIRST -> startHold?.let { path.moveTo(0, it.first) }
        FragmentPivot.LAST -> endHold?.let { path.moveTo(path.lastIndex, it.first) }
        FragmentPivot.CENTROID -> Unit
    }
    // VS adds the carrier velocity of a body end to each node, so only the rest is passed in.
    val initial = velocities?.meanRelative(run, carrierVelocity(startAnchor.point, startHold), carrierVelocity(endAnchor.point, endHold))
        ?: Vector3d()
    val chain = makeVineChain(
        path, startHold?.second ?: ChainEndpoint.Free, endHold?.second ?: ChainEndpoint.Free, initial, targetSpacing = layAt, width = width,
    ) ?: return null
    val vine = WoggakVine(id, chain.id, startAnchor, endAnchor, fromBreak, spacing, width).also { it.dropsOnFade = dropsOnFade }
    addVine(vine, path, fallbackHome)
    return vine
}

private fun WoggakVineAnchor?.kept(): WoggakVineAnchor =
    if (this == null || released) WoggakVineAnchor(null) else WoggakVineAnchor(point)

/**
 * World position and endpoint of [anchor]; null for a free end, and an anchor that lost its hold is released.
 * A joined end stays: its target can be in a chunk that is not loaded, and followJoint frees it when the target is gone.
 */
private fun ServerLevel.holdOf(anchor: WoggakVineAnchor): Pair<Vector3d, ChainEndpoint>? {
    val point = anchor.point ?: return null
    return attachment(point).also { if (it == null && point.joint == null) anchor.released = true }
}

private fun List<Vector3d>.moveTo(index: Int, target: Vector3dc) {
    val shift = Vector3d(target).sub(this[index])
    for (p in this) p.add(shift)
}

/** The velocity VS gives a node held at [hold]: the ship's point velocity for a body end, else zero. */
private fun ServerLevel.carrierVelocity(point: VinePoint?, hold: Pair<Vector3d, ChainEndpoint>?): Vector3d {
    if (hold == null || hold.second !is ChainEndpoint.Body) return Vector3d()
    val ship = point?.shipId?.let { shipObjectWorld.allShips.getById(it) } ?: return Vector3d()
    return ship.pointVelocity(hold.first, Vector3d())
}

private fun ServerLevel.carrierVelocity(anchor: WoggakVineAnchor): Vector3d {
    val point = anchor.point
    if (anchor.released || point == null) return Vector3d()
    return carrierVelocity(point, attachment(point))
}

/** Mean of the [run] node velocities less the carrier velocity, which VS spreads from [start] to [end]. */
private fun DoubleArray.meanRelative(run: IntRange, start: Vector3dc, end: Vector3dc): Vector3d {
    val sum = Vector3d()
    val carrier = Vector3d()
    val span = (run.last - run.first).toDouble()
    var count = 0
    for (i in run) {
        val k = i * 3
        if (this[k].isNaN()) continue
        carrier.set(start).lerp(end, (i - run.first) / span)
        sum.add(this[k] - carrier.x, this[k + 1] - carrier.y, this[k + 2] - carrier.z)
        count++
    }
    return if (count == 0) sum else sum.div(count.toDouble())
}

@OptIn(GameTickOnly::class)
internal fun ServerLevel.puffVine(chain: ServerChain, parts: Int) {
    val nodes = chain.status.nodeCount
    if (nodes < 1) return
    var positions = DoubleArray(nodes * 3)
    if (chain.copyNodePositions(positions) != nodes) return
    if (parts > 1 && nodes >= 2) positions = positions.toFine(nodes, parts)
    val moss = BlockParticleOption(ParticleTypes.BLOCK, EKBlocks.WOHLON_MOSS.get().defaultBlockState())
    var puffs = 0
    var i = 0
    while (i * 3 < positions.size && puffs < MAX_PUFFS) {
        val k = i * 3
        sendParticles(moss, positions[k], positions[k + 1], positions[k + 2], 2, 0.08, 0.08, 0.08, 0.02)
        puffs++
        i += PUFF_STEP
    }
}

/** [fineLink] is the fine link (see [fineParts]) of chain link [link] at the hit. */
class VinePick internal constructor(val vine: WoggakVine, val chain: ServerChain, val link: Int, val hit: Vector3d, internal val fineLink: Int)

/** The fine link at the share [along] of chain link [link]. */
internal fun fineLinkAt(link: Int, along: Double, parts: Int): Int = link * parts + (along * parts).toInt().coerceIn(0, parts - 1)

/** A client's pick on the drawn rope: [along] is the share of chain link [link] at the hit; no vine when not [hit]. */
internal class VineAim {
    var hit = false
    var chain = 0L
    var link = 0
    var along = 0.0
    var tick = 0L
}

internal fun ServerPlayer.takeVineAim(hit: Boolean, chain: Long, link: Int, along: Double) {
    val level = serverLevel()
    val aim = level.woggakVines.aims.getOrPut(uuid) { VineAim() }
    aim.hit = hit && link >= 0 && along.isFinite()
    aim.chain = chain
    aim.link = link
    aim.along = if (along.isFinite()) along.coerceIn(0.0, 1.0) else 0.0
    aim.tick = level.gameTime
}

/**
 * The unfaded vine link nearest along the player's look, closer than any block and [PICK_REACH]. A fresh client aim
 * decides it, as the client picks the rope where it draws it; the server rope plays ahead of that by the frame delay.
 */
@OptIn(GameTickOnly::class)
internal fun ServerLevel.pickWoggakVine(player: Player): VinePick? {
    val data = woggakVines
    if (data.vines.isEmpty()) return null
    val aim = data.aims[player.uuid]
    if (aim != null && gameTime - aim.tick <= AIM_MAX_AGE_TICKS) return if (aim.hit) aimedPick(data, player, aim) else null
    val eye = player.eyePosition
    val look = player.getViewVector(1f)
    val reachEnd = eye.add(look.scale(PICK_REACH))
    val blockHit = clip(ClipContext(eye, reachEnd, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player))
    val origin = Vector3d(eye.x, eye.y, eye.z)
    val dir = Vector3d(look.x, look.y, look.z)

    var best: VinePick? = null
    var bestT = blockHit.location.distanceTo(eye)
    for (vine in data.vines) {
        if (vine.fadeStart >= 0) continue
        val chain = shipObjectWorld.allChains.getById(vine.chain) ?: continue
        val nodes = chain.status.nodeCount
        if (nodes < 2) continue
        if (data.scratch.size < nodes * 3) data.scratch = DoubleArray(nodes * 3)
        if (chain.copyNodePositions(data.scratch) != nodes) continue
        for (link in 0 until nodes - 1) {
            val t = data.scratch.rayHitsSegment(origin, dir, link * 3, bestT, vine.width * 0.5)
            if (t < 0) continue
            bestT = t
            val hit = Vector3d(dir).mul(t).add(origin)
            best = VinePick(vine, chain, link, hit, fineLinkAt(link, data.scratch.shareAlong(link * 3, hit), vine.parts))
        }
    }
    return best
}

/** The client's [aim] when its link is near the player's look, in reach, and no block is well in front of it. */
@OptIn(GameTickOnly::class)
private fun ServerLevel.aimedPick(data: WoggakVineData, player: Player, aim: VineAim): VinePick? {
    val vine = data.vines.firstOrNull { it.chain.value == aim.chain && it.fadeStart < 0 } ?: return null
    val chain = shipObjectWorld.allChains.getById(vine.chain) ?: return null
    val nodes = chain.status.nodeCount
    if (aim.link !in 0 until nodes - 1) return null
    if (data.scratch.size < nodes * 3) data.scratch = DoubleArray(nodes * 3)
    if (chain.copyNodePositions(data.scratch) != nodes) return null
    val p = data.scratch
    val k = aim.link * 3
    val u = aim.along
    val hit = Vector3d(p[k] + (p[k + 3] - p[k]) * u, p[k + 1] + (p[k + 4] - p[k + 1]) * u, p[k + 2] + (p[k + 5] - p[k + 2]) * u)
    val eye = player.eyePosition
    val look = player.getViewVector(1f)
    val ox = hit.x - eye.x; val oy = hit.y - eye.y; val oz = hit.z - eye.z
    val ahead = ox * look.x + oy * look.y + oz * look.z
    val distSq = ox * ox + oy * oy + oz * oz
    if (ahead < 0 || distSq > (PICK_REACH + AIM_SLACK) * (PICK_REACH + AIM_SLACK)) return null
    if (distSq - ahead * ahead > AIM_SLACK * AIM_SLACK) return null
    val end = eye.add(look.scale(ahead))
    val block = clip(ClipContext(eye, end, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player))
    if (block.location.distanceTo(eye) + AIM_SLACK < ahead) return null
    return VinePick(vine, chain, aim.link, hit, fineLinkAt(aim.link, aim.along, vine.parts))
}

/** The node of [pick]'s link nearest to the hit point. */
@OptIn(GameTickOnly::class)
internal fun ServerLevel.nearestNode(pick: VinePick): Int {
    val data = woggakVines
    val nodes = pick.chain.status.nodeCount
    if (data.scratch.size < nodes * 3) data.scratch = DoubleArray(nodes * 3)
    if (pick.chain.copyNodePositions(data.scratch) != nodes) return pick.link
    val k = pick.link * 3
    val p = data.scratch
    val d0 = pick.hit.distanceSquared(p[k], p[k + 1], p[k + 2])
    val d1 = pick.hit.distanceSquared(p[k + 3], p[k + 4], p[k + 5])
    return if (d1 < d0) pick.link + 1 else pick.link
}

@OptIn(GameTickOnly::class)
internal fun shearWoggakVine(player: Player, hand: InteractionHand): CompoundEventResult<ItemStack> {
    if (player.getItemInHand(hand).item !is ShearsItem) return CompoundEventResult.pass()
    return cutWoggakVine(player, hand)
}

@OptIn(GameTickOnly::class)
internal fun cutWoggakVine(player: Player, hand: InteractionHand): CompoundEventResult<ItemStack> {
    val stack = player.getItemInHand(hand)
    val level = player.level() as? ServerLevel ?: return CompoundEventResult.pass()
    val data = level.woggakVines
    // Shears in both hands send a use packet for each hand on one click.
    if (data.lastPlayerCut[player.uuid] == level.gameTime) return CompoundEventResult.pass()
    val pick = level.pickWoggakVine(player) ?: return CompoundEventResult.pass()
    val firstPiece = data.vines.size
    if (!level.splitWoggakVine(pick.vine, pick.chain, false, pick.fineLink)) return CompoundEventResult.pass()
    data.lastPlayerCut[player.uuid] = level.gameTime
    val pieces = data.vines.subList(firstPiece, data.vines.size).toList()
    data.remove(pick.vine)
    if (player.isCreative) {
        // Fade now, so that only the pieces this cut set free lose the drop, not anchored ones that fade later.
        data.startFadeOfUnanchored(level.gameTime) { level.isJointWaiting(data, it) }
        for (piece in pieces) if (piece.fadeStart >= 0) piece.dropsOnFade = false
    }
    data.anchorsDirty = true
    data.jointsDirty = true
    data.setDirty()
    level.playSound(null, pick.hit.x, pick.hit.y, pick.hit.z, EKSounds.WOGGAK_VINE_CUT.get(), SoundSource.PLAYERS, 1f, 1f)
    stack.hurtAndBreak(1, player) { it.broadcastBreakEvent(hand) }
    (player as? ServerPlayer)?.swing(hand, true)
    return CompoundEventResult.interruptTrue(stack)
}

/** The share along the segment at [k] of the point nearest to [hit]. */
private fun DoubleArray.shareAlong(k: Int, hit: Vector3dc): Double {
    val ux = this[k + 3] - this[k]; val uy = this[k + 4] - this[k + 1]; val uz = this[k + 5] - this[k + 2]
    val lengthSq = ux * ux + uy * uy + uz * uz
    if (lengthSq <= 0.0) return 0.0
    return (((hit.x() - this[k]) * ux + (hit.y() - this[k + 1]) * uy + (hit.z() - this[k + 2]) * uz) / lengthSq).coerceIn(0.0, 1.0)
}

/**
 * Ray distance to the closest approach of the ray and the segment at [k], or -1 when that approach is
 * farther than [radius] from the segment or past [maxT].
 */
internal fun DoubleArray.rayHitsSegment(origin: Vector3d, dir: Vector3d, k: Int, maxT: Double, radius: Double = SHEAR_RADIUS): Double {
    val ax = this[k]; val ay = this[k + 1]; val az = this[k + 2]
    val ux = this[k + 3] - ax; val uy = this[k + 4] - ay; val uz = this[k + 5] - az
    val wx = origin.x - ax; val wy = origin.y - ay; val wz = origin.z - az
    val a = dir.x * dir.x + dir.y * dir.y + dir.z * dir.z
    val b = dir.x * ux + dir.y * uy + dir.z * uz
    val c = ux * ux + uy * uy + uz * uz
    val d = dir.x * wx + dir.y * wy + dir.z * wz
    val e = ux * wx + uy * wy + uz * wz
    val den = a * c - b * b
    var s = if (den > 1e-12) ((b * e - c * d) / den) else 0.0
    var u = if (c > 1e-12) ((b * s + e) / c).coerceIn(0.0, 1.0) else 0.0
    s = ((b * u - d) / a)
    if (s < 0 || s > maxT) return -1.0
    if (c > 1e-12) u = ((b * s + e) / c).coerceIn(0.0, 1.0)
    val dx = origin.x + dir.x * s - (ax + ux * u)
    val dy = origin.y + dir.y * s - (ay + uy * u)
    val dz = origin.z + dir.z * s - (az + uz * u)
    return if (dx * dx + dy * dy + dz * dz <= radius * radius) s else -1.0
}
