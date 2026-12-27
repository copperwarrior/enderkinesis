package org.shipwrights.enderkinesis.client

import dev.architectury.networking.NetworkManager
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import net.minecraft.client.multiplayer.ClientLevel
import org.joml.Matrix4dc
import org.joml.Vector3d
import org.shipwrights.enderkinesis.util.TICKS_PER_SECOND
import org.shipwrights.enderkinesis.vine.StrikeRecipe
import org.shipwrights.enderkinesis.vine.StrikeRope
import org.shipwrights.enderkinesis.vine.StrikeShape
import org.shipwrights.enderkinesis.vine.VinePoint
import org.shipwrights.enderkinesis.vine.WOGGAK_VINE_STRIKE
import org.shipwrights.enderkinesis.vine.WOGGAK_VINE_STRIKE_DROP
import org.shipwrights.enderkinesis.vine.readStrike
import org.shipwrights.enderkinesis.vine.splitNode
import org.valkyrienskies.core.api.ships.ClientShip
import org.valkyrienskies.mod.common.shipObjectWorld

/** Rule 2 backstop: after this many ticks past its last landing, a strike stops, even with no word of a vine. */
private const val MAX_WAIT_TICKS = 200
/** Rule 2 cap on strikes at one time; a full list drops the oldest. */
private const val MAX_STRIKES = 16

/**
 * Draws the flying vines of a Ritual of Capturing from the server's recipe. The real vines of one tree stay hidden
 * until VS shows the chains of them all; then they take over together.
 */
internal object VineStrikeClient {
    enum class Phase { DRAWN, BLENDING, GONE }

    class Rope(val plan: StrikeRope, val shape: StrikeShape) {
        var phase = Phase.DRAWN
        /** Set once the real vine is synced, so a later loss of it ends the drawn copy too. */
        var seen = false
        var blend: RopeBlend? = null
        val landed: Boolean get() = shape.landed
    }

    class Strike(val recipe: StrikeRecipe) {
        var age = 0
        val ropes = recipe.ropes.map { Rope(it, StrikeShape(it, recipe.hull)) }
        val lastTick = (recipe.ropes.maxOf { it.lands } * TICKS_PER_SECOND).toInt() + MAX_WAIT_TICKS

        /** The trunk nodes where the live branches of rope [trunk] leave it, in order. */
        fun splitNodes(trunk: Int): IntArray = ropes.filter { it.plan.trunk == trunk && it.phase != Phase.GONE }
            .map { splitNode(it.plan.split, ropes[trunk].shape.links) }.sorted().toIntArray()
    }

    val strikes = ArrayList<Strike>()
    private val byVine = Long2ObjectOpenHashMap<Rope>()
    private val start = Vector3d()

    fun init() {
        NetworkManager.registerReceiver(NetworkManager.Side.S2C, WOGGAK_VINE_STRIKE) { buf, ctx ->
            val recipe = buf.readStrike()
            ctx.queue { begin(Strike(recipe)) }
        }
        NetworkManager.registerReceiver(NetworkManager.Side.S2C, WOGGAK_VINE_STRIKE_DROP) { buf, ctx ->
            val id = buf.readLong()
            val ropes = buf.readIntIdList()
            ctx.queue { strikes.firstOrNull { it.recipe.id == id }?.let { s -> ropes.forEach { i -> s.ropes.getOrNull(i)?.let(::end) } } }
        }
    }

    private fun begin(strike: Strike) {
        if (strikes.size >= MAX_STRIKES) strikes.removeAt(0).ropes.forEach(::end)
        strikes.add(strike)
        for (rope in strike.ropes) byVine.put(rope.plan.vineId, rope)
    }

    private fun end(rope: Rope) {
        rope.phase = Phase.GONE
        rope.blend = null
        byVine.remove(rope.plan.vineId)
        WoggakVineRenderer.forgetStrikeVine(rope.plan.vineId)
    }

    fun clear() {
        strikes.clear()
        byVine.clear()
    }

    /** True while the real vine [key] stays hidden behind its drawn copy. */
    fun hides(key: Long): Boolean = !byVine.isEmpty() && byVine.get(key)?.phase == Phase.DRAWN

    /** Mixes the drawn copy into the [count] nodes of the real vine [key] in [out] for a short time after the hand-off. */
    fun blendInto(key: Long, out: DoubleArray, count: Int) {
        if (byVine.isEmpty()) return
        val rope = byVine.get(key) ?: return
        if (rope.blend?.mixInto(out, count) == false) end(rope)
    }

    fun tick() {
        strikes.removeIf { strike ->
            if (++strike.age > strike.lastTick) strike.ropes.forEach { if (it.phase != Phase.GONE) end(it) }
            strike.ropes.all { it.phase == Phase.GONE }
        }
    }

    /** Lays each drawn rope for this frame on its ship's render place, and hands over the trees whose real vines are here. */
    fun pose(level: ClientLevel, partialTicks: Float) {
        for (strike in strikes) {
            val seconds = (strike.age + partialTicks.toDouble()) / TICKS_PER_SECOND
            val shipToWorld = level.renderShip(strike.recipe.shipId)
            for (rope in strike.ropes) {
                if (shipToWorld != null && level.findStart(strike, rope)) rope.shape.fill(seconds, start, shipToWorld) else rope.shape.hide()
                if (rope.phase == Phase.BLENDING && rope.shape.count >= 2) rope.blend?.take(rope.shape.nodes, rope.shape.count)
            }
            for (i in strike.ropes.indices) if (strike.ropes[i].plan.isTrunk) handOver(level, strike, i)
        }
    }

    private fun handOver(level: ClientLevel, strike: Strike, trunk: Int) {
        var waits = false
        for (i in trunk until strike.ropes.size) {
            val rope = strike.ropes[i]
            if (!rope.isOf(trunk, i) || rope.phase != Phase.DRAWN) continue
            val synced = WoggakVineRenderer.isSynced(rope.plan.vineId)
            if (rope.seen && !synced) { end(rope); continue }
            rope.seen = synced
            if (!synced || !WoggakVineRenderer.showsChain(level, rope.plan.vineId)) waits = true
        }
        if (waits) return
        for (i in trunk until strike.ropes.size) {
            val rope = strike.ropes[i]
            if (!rope.isOf(trunk, i) || rope.phase != Phase.DRAWN) continue
            // With no drawn shape (the ship is not here) there is nothing to blend from.
            if (rope.shape.count < 2) { end(rope); continue }
            rope.phase = Phase.BLENDING
            rope.blend = RopeBlend().take(rope.shape.nodes, rope.shape.count)
            WoggakVineRenderer.adoptStrikeVine(rope.plan.vineId)
        }
    }

    private fun Rope.isOf(trunk: Int, index: Int) = index == trunk || plan.trunk == trunk

    private fun ClientLevel.renderShip(id: Long): Matrix4dc? = (shipObjectWorld.allShips.getById(id) as? ClientShip)?.renderTransform?.shipToWorld

    /** Puts the world point where [rope] starts now into [start]; false when it is not here. */
    private fun ClientLevel.findStart(strike: Strike, rope: Rope): Boolean {
        val anchor: VinePoint = rope.plan.anchor ?: run {
            val trunk = strike.ropes[rope.plan.trunk].shape
            if (trunk.count == 0) return false
            trunk.splitPoint(rope.plan.split, start)
            return true
        }
        start.set(anchor.local)
        val ship = anchor.shipId ?: return true
        (renderShip(ship) ?: return false).transformPosition(start)
        return true
    }
}
