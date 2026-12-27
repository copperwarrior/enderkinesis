package org.shipwrights.enderkinesis.client

import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.core.SectionPos
import net.minecraft.nbt.CompoundTag
import net.minecraft.world.InteractionHand
import net.minecraft.world.entity.player.Player
import net.minecraft.world.level.chunk.ChunkStatus
import org.joml.Vector3d
import org.joml.Vector3dc
import org.shipwrights.enderkinesis.vine.VineObstacles
import org.shipwrights.enderkinesis.vine.VinePoint
import org.shipwrights.enderkinesis.vine.VineRoute
import org.shipwrights.enderkinesis.vine.WoggakVineItem
import org.shipwrights.enderkinesis.vine.newVineId
import org.shipwrights.enderkinesis.vine.newVineLength
import org.shipwrights.enderkinesis.vine.vineObstacles
import org.shipwrights.enderkinesis.vine.woggakVineReach

/** A creative link has no limit, so only the drawn vine stops here. */
private const val CREATIVE_REACH = 256.0
/** Rule 2 cap on the block tests for one route; most routes need under 200. */
private const val MAX_ROUTE_TESTS = 2000
/** A route stays while both ends are this near (squared) to its ends, or until this many ticks for changed blocks. */
private const val MOVED_SQ = 0.05 * 0.05
private const val RECHECK_TICKS = 20L
/** The real vine can come just after the packet that clears the mark, so the drawn vine stays for this many ticks. */
private const val KEEP_TICKS = 1
/** A mark that stays longer than this after a real vine took over belongs to another link from the same point. */
private const val TAKEN_TICKS = 2

/** The marked Woggak Vines in the hands of all players in view. The mark is in the item's NBT, so no packet is needed. */
internal object HandVineClient {
    class HandVine(val player: Player, val hand: InteractionHand, internal var tag: CompoundTag) {
        val mark: VinePoint = VinePoint.load(tag)
        /** Stands in for a vine id, for the leaf pattern. */
        val key = newVineId()
        val curve = HandVineCurve()
        internal var reach = 0.0
        internal var unseen = 0
        internal var takenTicks = -1
        internal var blockGone = false
        val shown: Boolean get() = takenTicks < 0 && !blockGone
        /** True when the hand is out of [reach], so the end does not come to the hand. */
        var short = false
            private set
        private val end = Vector3d()
        private val routedStart = Vector3d(Double.NaN)
        private val routedEnd = Vector3d(Double.NaN)
        private var routedTick = Long.MIN_VALUE
        private var seenTick = Long.MIN_VALUE

        /** Lays [curve] for this frame from the marked point, now at [start] in the world. */
        fun lay(level: ClientLevel, start: Vector3dc, partialTick: Float) {
            heldItemPoint(player, hand, partialTick, end)
            short = handVineEnd(start, end, reach, end)
            if (seenTick != level.gameTime) {
                seenTick = level.gameTime
                if (isMoved(start)) route(level, start) else curve.keep()
            }
            curve.lay(start, end, partialTick)
        }

        private fun isMoved(start: Vector3dc): Boolean =
            // Not "greater than": the first compare is with NaN.
            !(start.distanceSquared(routedStart) <= MOVED_SQ && end.distanceSquared(routedEnd) <= MOVED_SQ) ||
                seenTick - routedTick >= RECHECK_TICKS

        private fun route(level: ClientLevel, start: Vector3dc) {
            routedStart.set(start); routedEnd.set(end); routedTick = seenTick
            val span = start.distance(end)
            val route = routeIn(level, start, end)
            route.lay(start, end, handVineSag(span, reach), newVineLength(span), MAX_ROUTE_TESTS)
            curve.follow(route, start, end)
        }

        /** Not on screen: the next frame that shows it makes a new route. */
        fun hide() {
            curve.clear()
            routedTick = Long.MIN_VALUE
            routedStart.set(Double.NaN)
            seenTick = Long.MIN_VALUE
        }
    }

    private var routeLevel: ClientLevel? = null
    private var obstacles: VineObstacles? = null
    private var route: VineRoute? = null

    private fun routeIn(level: ClientLevel, start: Vector3dc, end: Vector3dc): VineRoute {
        if (routeLevel !== level || obstacles == null) {
            routeLevel = level
            obstacles = vineObstacles(level).also { route = VineRoute(it) }
        }
        obstacles!!.findShips(level, start, end)
        return route!!
    }

    val marked = ArrayList<HandVine>()
    private val HANDS = InteractionHand.values()

    fun clear() {
        marked.clear()
        routeLevel = null; obstacles = null; route = null
    }

    fun tick(level: ClientLevel) {
        for (held in marked) held.unseen++
        for (player in level.players()) for (hand in HANDS) see(level, player, hand)
        if (marked.isEmpty()) return
        marked.removeIf { held ->
            val gone = held.unseen > KEEP_TICKS
            if (gone) WoggakVineRenderer.forgetHandVine(held.key)
            gone
        }
    }

    private fun see(level: ClientLevel, player: Player, hand: InteractionHand) {
        val stack = player.getItemInHand(hand)
        val tag = WoggakVineItem.markOf(stack) ?: return
        if (player.isSpectator) return
        var held = marked.firstOrNull { it.player === player && it.hand == hand }
        // Each sync of the stack brings a new tag object, also when only the count changed.
        if (held != null && held.tag !== tag) {
            if (held.tag == tag) {
                held.tag = tag
            } else {
                marked.remove(held)
                WoggakVineRenderer.forgetHandVine(held.key)
                held = null
            }
        }
        if (held == null) {
            if (!WoggakVineItem.isIn(tag, level)) return
            held = HandVine(player, hand, tag).also(marked::add)
        }
        held.unseen = 0
        held.reach = if (player.isCreative) CREATIVE_REACH else woggakVineReach(stack.count)
        held.blockGone = level.isMarkGone(held.mark)
        if (held.takenTicks >= 0 && ++held.takenTicks > TAKEN_TICKS) held.takenTicks = -1
    }

    /** False while the chunk is not here, as on the server; the renderer checks the ship or vine of a mark. */
    private fun ClientLevel.isMarkGone(mark: VinePoint): Boolean {
        if (mark.joint != null) return false
        val pos = mark.block
        val chunk = chunkSource.getChunk(SectionPos.blockToSectionCoord(pos.x), SectionPos.blockToSectionCoord(pos.z), ChunkStatus.FULL, false)
            ?: return false
        return chunk.getBlockState(pos).getCollisionShape(this, pos).isEmpty
    }

    /**
     * The hand vine that a new real vine replaces, which then stops; [startsAt] tells if that vine starts at a mark.
     * Two players can mark one point: a hand whose mark is gone made the link, but the sync of another player's hand
     * can come after the vine.
     */
    inline fun takeOver(startsAt: (VinePoint) -> Boolean): HandVine? {
        var found: HandVine? = null
        for (held in marked) {
            if (held.takenTicks >= 0 || !startsAt(held.mark)) continue
            val linked = WoggakVineItem.markOf(held.player.getItemInHand(held.hand)) == null
            if (linked || found == null) found = held
            if (linked) break
        }
        found?.takenTicks = 0
        return found
    }
}
