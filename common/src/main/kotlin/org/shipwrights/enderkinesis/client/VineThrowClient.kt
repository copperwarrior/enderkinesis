package org.shipwrights.enderkinesis.client

import dev.architectury.networking.NetworkManager
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.world.entity.player.Player
import org.joml.Vector3d
import org.shipwrights.enderkinesis.vine.ThrowFlight
import org.shipwrights.enderkinesis.vine.WOGGAK_VINE_THROW_END
import org.shipwrights.enderkinesis.vine.WOGGAK_VINE_THROW_START
import org.shipwrights.enderkinesis.vine.clientVineHold
import org.shipwrights.enderkinesis.vine.handPoint
import org.shipwrights.enderkinesis.vine.stepFlight

/** Rule 2 backstop: a landed flight hands over to its vine after this many ticks, even with no frame of the let-go. */
private const val MAX_LANDING_TICKS = 40
/** Rule 2 cap on flights at one time; a full list drops the oldest. */
private const val MAX_FLIGHTS = 32

/**
 * Flies the thrown tips from the server's start packets, and draws a stand-in rope for the whole flight. The real
 * chain grows by a node each physics tick but comes in a few frames a second, so it only shows from its let-go frame.
 */
object VineThrowClient {
    class Flight(val id: Long, val chain: Long, val throwerId: Int, val side: Double, val flight: ThrowFlight) {
        internal val next = Vector3d()
        internal val previousTip = Vector3d(flight.tip)
        /** Set by the server's end packet. */
        internal var serverEnded = false
        /** Set once the vine is drawn at or after its let-go; the stand-in rope stops then. */
        internal var shown = false
        /** The first chain frame tick that shows the let-go, from the end packet. */
        internal var releaseTick = Long.MAX_VALUE
        internal var landingTicks = 0
    }

    val flights = ArrayList<Flight>()
    private val path = RopePath()
    /** The last [sampleRope] result, xyz per node. */
    val rope: DoubleArray get() = path.rope
    private val hidden = LongOpenHashSet()
    private val blends = Long2ObjectOpenHashMap<RopeBlend>()

    /** True while the real vine of [chain] stays hidden behind a flight's stand-in rope. */
    fun hides(chain: Long): Boolean = hidden.contains(chain)

    fun init() {
        NetworkManager.registerReceiver(NetworkManager.Side.S2C, WOGGAK_VINE_THROW_START) { buf, ctx ->
            val id = buf.readLong()
            val chain = buf.readLong()
            val thrower = buf.readVarInt()
            val side = buf.readByte().toDouble()
            val start = Vector3d(buf.readDouble(), buf.readDouble(), buf.readDouble())
            val velocity = Vector3d(buf.readDouble(), buf.readDouble(), buf.readDouble())
            val length = buf.readDouble()
            require(start.isFinite && velocity.isFinite && length > 0 && length.isFinite()) { "Bad Woggak Vine throw $id" }
            ctx.queue { begin(Flight(id, chain, thrower, side, ThrowFlight(start, velocity, length))) }
        }
        NetworkManager.registerReceiver(NetworkManager.Side.S2C, WOGGAK_VINE_THROW_END) { buf, ctx ->
            val id = buf.readLong()
            val chain = buf.readLong()
            val releaseTick = buf.readLong()
            ctx.queue { finish(id, chain, releaseTick) }
        }
    }

    private fun begin(flight: Flight) {
        if (flights.any { it.id == flight.id }) return
        if (flights.size >= MAX_FLIGHTS) drop(flights.removeAt(0))
        flights.add(flight)
        hidden.add(flight.chain)
    }

    private fun finish(id: Long, chain: Long, releaseTick: Long) {
        val flight = flights.firstOrNull { it.id == id } ?: return
        flight.serverEnded = true
        flight.releaseTick = releaseTick
        flight.flight.end()
        val player = Minecraft.getInstance().player
        // The thrower passes through the vine that lands round it, as after a let-go.
        if (chain != 0L && player != null && player.id == flight.throwerId) clientVineHold.startGrace(chain)
    }

    fun clear() {
        flights.clear()
        hidden.clear()
        blends.clear()
    }

    private fun drop(f: Flight) {
        hidden.remove(f.chain)
        WoggakVineRenderer.forgetFlight(f.id)
    }

    private fun handOver(level: ClientLevel, f: Flight) {
        val count = sampleRope(level, f, 1f)
        blendFrom(f.chain, rope, count)
        f.shown = true
        drop(f)
    }

    /** The vine of [chain] starts from the stand-in shape in the first [count] nodes of [nodes]. */
    internal fun blendFrom(chain: Long, nodes: DoubleArray, count: Int) {
        if (count < 2) return
        // Rule 2: a vine that went before it drew leaves its blend; a full map starts again.
        if (blends.size >= MAX_FLIGHTS) blends.clear()
        blends.put(chain, RopeBlend().take(nodes, count))
    }

    /** Mixes the last stand-in shape into the [count] drawn nodes of [chain] in [out] for a short time after the hand-off. */
    fun blendInto(chain: Long, out: DoubleArray, count: Int) {
        if (blends.isEmpty() || count < 2) return
        if (blends.get(chain)?.mixInto(out, count) == false) blends.remove(chain)
    }

    fun tick(level: ClientLevel) {
        if (flights.isEmpty()) return
        val local = Minecraft.getInstance().player ?: return
        val iterator = flights.iterator()
        while (iterator.hasNext()) {
            val f = iterator.next()
            if (!f.shown && f.serverEnded && WoggakVineRenderer.isDrawable(level, f.chain) &&
                WoggakVineRenderer.showsTick(f.chain, f.releaseTick)
            ) handOver(level, f)
            // The vine comes out of the thrower's hand, so the thrower passes through it while it pays out.
            if (!f.serverEnded && local.id == f.throwerId) clientVineHold.startGrace(f.chain)
            if (!f.shown) {
                f.previousTip.set(f.flight.tip)
                if (!f.flight.ended) level.stepFlight(f.flight, level.getEntity(f.throwerId) ?: local, f.next)
            }
            if (f.serverEnded && (f.shown || ++f.landingTicks > MAX_LANDING_TICKS)) {
                iterator.remove()
                drop(f)
            }
        }
    }

    /**
     * The drawn rope of [f] at [partialTick] into [rope]: from the thrower's hand along the path to the tip, in links of
     * the vine spacing from the hand, so the leaves stay in place as the rope grows. Returns the node count; 0 once the
     * real vine shows.
     */
    fun sampleRope(level: ClientLevel, f: Flight, partialTick: Float): Int {
        if (f.shown) return 0
        val points = f.flight.points
        val n = maxOf(f.flight.count, 2)
        val raw = path.reserve(n)
        val thrower = level.getEntity(f.throwerId) as? Player
        if (thrower != null) {
            val hand = handPoint(
                thrower.getEyePosition(partialTick), thrower.getViewVector(partialTick), thrower.getViewYRot(partialTick), f.side,
            )
            raw[0] = hand.x; raw[1] = hand.y; raw[2] = hand.z
        } else {
            raw[0] = points[0]; raw[1] = points[1]; raw[2] = points[2]
        }
        System.arraycopy(points, 3, raw, 3, (n - 2) * 3)
        val k = (n - 1) * 3
        val t = partialTick.toDouble()
        val tip = f.flight.tip
        raw[k] = f.previousTip.x + (tip.x - f.previousTip.x) * t
        raw[k + 1] = f.previousTip.y + (tip.y - f.previousTip.y) * t
        raw[k + 2] = f.previousTip.z + (tip.z - f.previousTip.z) * t
        return path.resample(n)
    }
}
