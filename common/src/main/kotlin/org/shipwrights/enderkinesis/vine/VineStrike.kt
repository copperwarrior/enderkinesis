package org.shipwrights.enderkinesis.vine

import dev.architectury.networking.NetworkManager
import io.netty.buffer.Unpooled
import it.unimi.dsi.fastutil.ints.IntArrayList
import java.util.Random
import net.minecraft.core.BlockPos
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.level.ChunkPos
import org.joml.Vector3d
import org.joml.Vector3dc
import org.shipwrights.enderkinesis.EnderkinesisMod
import org.shipwrights.enderkinesis.util.TICKS_PER_SECOND
import org.valkyrienskies.core.api.chains.ChainEndpoint
import org.valkyrienskies.core.api.chains.ChainLifecycle
import org.valkyrienskies.core.api.ships.ServerShip
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.dimensionId
import org.valkyrienskies.mod.common.shipObjectWorld
import kotlin.math.ceil

/** S2C: the recipe of one Ritual of Capturing strike; each client draws the flying vines from it. */
val WOGGAK_VINE_STRIKE: ResourceLocation = EnderkinesisMod.id("woggak_vine/strike")
/** S2C: ropes of a strike that this client must not draw or wait for any more. */
val WOGGAK_VINE_STRIKE_DROP: ResourceLocation = EnderkinesisMod.id("woggak_vine/strike_drop")

/** Chains and nodes that all strikes together may make in one tick; the other landed vines wait for the next tick. */
internal const val STRIKE_CHAINS_PER_TICK = 8
internal const val STRIKE_NODES_PER_TICK = 256
/** Blocks from a vine's anchor to the ship's centre past which a ship that moves off is lost to that vine. */
internal const val STRIKE_REACH = STRIKE_RANGE * 1.5

/**
 * One trunk and its branches: [ropes] are recipe indices, the trunk first. They get their chains together, so each
 * branch starts on a node of a trunk that still lies in its landed shape.
 */
internal class StrikeTree(val ropes: List<Int>, val landTick: Int) {
    /** The ropes whose chains are made and are not yet seen active; null while the tree flies. */
    var made: MutableList<Int>? = null
}

/** A strike in flight. Not saved: a vine that did not land before a server stop never comes, a landed one is an ordinary vine. */
internal class VineStrike(val recipe: StrikeRecipe) {
    var age = 0
    val trees: MutableList<StrikeTree> = strikeTrees(recipe.ropes).toMutableList()
}

internal fun strikeTrees(ropes: List<StrikeRope>): List<StrikeTree> = ropes.indices.filter { ropes[it].isTrunk }.map { trunk ->
    val tree = listOf(trunk) + ropes.indices.filter { ropes[it].trunk == trunk }
    StrikeTree(tree, ceil(tree.maxOf { ropes[it].lands } * TICKS_PER_SECOND).toInt())
}

/** A rope laid in the world as it lands. [splitNode] is the trunk's node that a branch leaves from. */
private class LaidRope(val rope: StrikeRope, val path: List<Vector3dc>, val links: Int, val from: Vector3dc, val splitNode: Int)

/** Starts a strike on ship [shipId]; false when the ship is gone or no direction round it gives a vine. */
@OptIn(GameTickOnly::class)
fun ServerLevel.startVineStrike(shipId: Long): Boolean {
    val ship = strikeShip(shipId) ?: return false
    val box = ship.shipAABB ?: return false
    val half = Vector3d((box.maxX() - box.minX()) * 0.5, (box.maxY() - box.minY()) * 0.5, (box.maxZ() - box.minZ()) * 0.5)
    val hull = StrikeHull.of(Vector3d(box.minX() + half.x, box.minY() + half.y, box.minZ() + half.z), half)
    val field = ShipStrikeField(this, ship)
    val ropes = StrikePlanner(hull, field, Random(random.nextLong()), ship.shipToWorld, ship.worldToShip).plan(field::ground)
    if (ropes.isEmpty()) return false
    val recipe = StrikeRecipe(newVineId(), shipId, hull, ropes)
    woggakVines.strikes += VineStrike(recipe)
    val buf = FriendlyByteBuf(Unpooled.buffer()).apply { writeStrike(recipe) }
    for (player in players()) NetworkManager.sendToPlayer(player, WOGGAK_VINE_STRIKE, FriendlyByteBuf(buf.copy()))
    buf.release()
    return true
}

/** The captured ship while it is in this level and in physics. */
@OptIn(GameTickOnly::class)
private fun ServerLevel.strikeShip(shipId: Long): ServerShip? =
    shipObjectWorld.loadedShips.getById(shipId)?.takeIf { it.chunkClaimDimension == dimensionId && it.bodyId != null && it.shipAABB != null }

@OptIn(GameTickOnly::class)
internal fun ServerLevel.tickVineStrikes(data: WoggakVineData) {
    if (data.strikes.isEmpty()) return
    // One budget for all strikes, so many rites at once still make few chains a tick.
    data.strikeBudget.reset()
    data.strikes.removeIf { strike ->
        strike.age++
        val ship = strikeShip(strike.recipe.shipId)
        strike.trees.removeIf { stepTree(data, strike, it, ship) }
        strike.trees.isEmpty()
    }
}

/** One tick of [tree]; true when it needs no more: its vines are live, or it is lost. */
@OptIn(GameTickOnly::class)
private fun ServerLevel.stepTree(data: WoggakVineData, strike: VineStrike, tree: StrikeTree, ship: ServerShip?): Boolean {
    val made = tree.made
    if (made != null) return settleTree(data, strike, made)
    val trunk = strike.recipe.ropes[tree.ropes[0]]
    if (ship == null || !canLand(trunk, strike.recipe.hull, ship)) {
        dropRopes(players(), strike, tree.ropes)
        return true
    }
    if (strike.age < tree.landTick) return false
    val laid = layTree(strike, tree, ship)
    val lost = tree.ropes.filter { strike.recipe.ropes[it].let { rope -> laid.none { l -> l.rope === rope } } }
    if (laid.isNotEmpty() && !data.strikeBudget.take(laid.sumOf { it.links + 1 }, laid.size)) return false
    makeTree(laid)
    dropRopes(players(), strike, lost)
    tree.made = tree.ropes.filterTo(ArrayList()) { it !in lost }
    return laid.isEmpty()
}

/** False when the block that [trunk] comes from is gone or not loaded, or the ship moved out of its reach. */
@OptIn(GameTickOnly::class)
private fun ServerLevel.canLand(trunk: StrikeRope, hull: StrikeHull, ship: ServerShip): Boolean {
    val anchor = checkNotNull(trunk.anchor) { "A strike tree with no anchor" }
    if (!isLoaded(anchor.block) || isAnchorBlockGone(anchor.block)) return false
    val world = attachment(anchor)?.first ?: return false
    return world.distance(ship.shipToWorld.transformPosition(hull.centre, Vector3d())) <= STRIKE_REACH
}

/** The ropes of [tree] as they lie now, the trunk first; a rope whose latch is gone or whose way is blocked is left out. */
@OptIn(GameTickOnly::class)
private fun ServerLevel.layTree(strike: VineStrike, tree: StrikeTree, ship: ServerShip): List<LaidRope> {
    val ropes = strike.recipe.ropes
    val field = ShipStrikeField(this, ship)
    val path = RopePath()
    val trunk = ropes[tree.ropes[0]]
    val start = attachment(checkNotNull(trunk.anchor))?.first ?: return emptyList()
    val laidTrunk = layRope(trunk, ship, field, start, 0, path) ?: return emptyList()
    // Each start is a node of the trunk as VS lays it: at an even step of its length.
    val starts = tree.ropes.drop(1).map { splitNode(ropes[it].split, laidTrunk.links) }
        .map { node -> node to path.at(node.toDouble() / laidTrunk.links, Vector3d()) }
    return listOf(laidTrunk) + tree.ropes.drop(1).mapIndexedNotNull { i, rope ->
        layRope(ropes[rope], ship, field, starts[i].second, starts[i].first, path)
    }
}

@Suppress("LongParameterList") // The rope, its ship, its start and the kept path buffer.
private fun ServerLevel.layRope(
    rope: StrikeRope, ship: ServerShip, field: ShipStrikeField, from: Vector3dc, splitNode: Int, path: RopePath,
): LaidRope? {
    if (!isLoaded(rope.latch.block) || isAnchorBlockGone(rope.latch.block)) return null
    // The ship can turn and move while the rope flies, so its straight stretch can now cut the hull or the ground.
    val fromShip = ship.worldToShip.transformPosition(from, Vector3d())
    val contact = Vector3d(rope.wrap[0], rope.wrap[1], rope.wrap[2])
    if (field.hull(fromShip, contact) != null || !field.isClear(fromShip, contact)) return null
    rope.lay(from, ship.shipToWorld, path)
    return LaidRope(rope, path.toList(), strikeLinks(path.length, rope.spacing), from, splitNode)
}

/** Makes the chains of a landed tree. From here on its ropes are ordinary Woggak Vines. */
@OptIn(GameTickOnly::class)
private fun ServerLevel.makeTree(laid: List<LaidRope>) {
    var trunk: WoggakVine? = null
    for (rope in laid) {
        val start = rope.rope.anchor ?: checkNotNull(trunk) { "A strike branch before its trunk" }.let {
            VinePoint(BlockPos.containing(rope.from.x(), rope.from.y(), rope.from.z()), rope.from, null, VineJoint(it.id, rope.splitNode, it.home))
        }
        val vine = makeRope(rope, start) ?: return
        if (rope.rope.isTrunk) {
            vine.thinning = 0
            trunk = vine
        }
    }
}

/** Null when the hull or the chains are not available. */
@OptIn(GameTickOnly::class)
private fun ServerLevel.makeRope(laid: LaidRope, start: VinePoint): WoggakVine? {
    val rope = laid.rope
    val hold = if (start.joint == null) attachment(start)?.second ?: return null else ChainEndpoint.Free
    val latch = attachment(rope.latch)?.second ?: return null
    val chain = makeVineChain(laid.path, hold, latch, targetSpacing = rope.spacing, width = rope.width) ?: return null
    val vine = WoggakVine(rope.vineId, chain.id, WoggakVineAnchor(start), WoggakVineAnchor(rope.latch), spacing = rope.spacing, width = rope.width)
    addVine(vine, laid.path)
    return vine
}

/**
 * Waits until VS shows each chain of [made] active. Then the vines need no strike any more; a player who does not track
 * a vine's chunk never gets it, so that player's drawn copy goes. A vine that failed is dropped for all.
 */
@OptIn(GameTickOnly::class)
private fun ServerLevel.settleTree(data: WoggakVineData, strike: VineStrike, made: MutableList<Int>): Boolean {
    val ropes = strike.recipe.ropes
    val failed = made.filter { data.vine(ropes[it].vineId) == null }
    dropRopes(players(), strike, failed)
    made.removeAll(failed)
    val chains = shipObjectWorld.allChains
    val live = made.all { data.vine(ropes[it].vineId)?.let { vine -> chains.getById(vine.chain)?.status?.lifecycle } == ChainLifecycle.ACTIVE }
    if (!live) return false
    for (player in players()) {
        dropRopes(listOf(player), strike, made.filter { !isTracking(player, data.vine(ropes[it].vineId)) })
    }
    return true
}

private fun ServerLevel.isTracking(player: ServerPlayer, vine: WoggakVine?): Boolean =
    vine != null && player in chunkSource.chunkMap.getPlayers(ChunkPos(vine.home), false)

private fun dropRopes(players: List<ServerPlayer>, strike: VineStrike, ropes: List<Int>) {
    if (ropes.isEmpty()) return
    for (player in players) {
        NetworkManager.sendToPlayer(player, WOGGAK_VINE_STRIKE_DROP, FriendlyByteBuf(Unpooled.buffer()).apply {
            writeLong(strike.recipe.id)
            writeIntIdList(IntArrayList(ropes))
        })
    }
}
