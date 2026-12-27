package org.shipwrights.enderkinesis.body

import net.minecraft.nbt.CompoundTag
import net.minecraft.server.level.ServerLevel
import org.valkyrienskies.core.api.bodies.ServerVsBody

/** A player chain's own unit. Two chains between the same anchors share it, which is harmless. */
fun chainUnitKey(a: GreatChainAnchorRef?, b: GreatChainAnchorRef?): String =
    "great_chain:${a?.shipId}:${a?.pos?.asLong()}:${b?.shipId}:${b?.pos?.asLong()}"

/** A link body with its saved hold. */
class HeldLink(val bodyId: Long, val hold: GreatChainLinkHold)

/** One chain record to register: [ids] in chain order, and an anchor only where the run reaches its saved end. */
class ChainPiece(val ids: LongArray, val anchorA: GreatChainAnchorRef?, val anchorB: GreatChainAnchorRef?, val unitKey: String)

/**
 * The records that [links] make: each unbroken run of one saved chain becomes a piece. Links whose hold has another
 * count than the chain's first-seen hold are dropped, as a corrupt save would give.
 */
fun chainPiecesOf(links: List<HeldLink>): List<ChainPiece> {
    val slots = LinkedHashMap<Long, LongArray>()
    val holds = HashMap<Long, GreatChainLinkHold>()
    for (link in links) {
        val hold = link.hold
        if (!GreatChainLinkHold.isReadable(hold)) continue
        val first = holds.getOrPut(hold.chainId) { hold }
        if (first.count != hold.count) continue
        slots.getOrPut(hold.chainId) { LongArray(hold.count) { NO_LINK } }[hold.index] = link.bodyId
    }
    val out = ArrayList<ChainPiece>()
    for ((chainId, ids) in slots) {
        val hold = holds.getValue(chainId)
        forEachRun(ids.size, { ids[it] != NO_LINK }) { from, to ->
            out.add(ChainPiece(ids.copyOfRange(from, to), hold.anchorA.takeIf { from == 0 }, hold.anchorB.takeIf { to == ids.size }, hold.unitKey))
        }
    }
    return out
}

// VS body ids are not negative.
private const val NO_LINK = Long.MIN_VALUE

/** Stores every link with its hold; staples are not stored, because the chain makes them again. */
internal object GreatChainLinkCodec : BodyCodec {
    override val kind: String = "great_chain_link"

    override fun save(level: ServerLevel, body: ServerVsBody): CompoundTag {
        val tag = CompoundTag()
        val hold = GreatChains.holdOf(level, body.id)
        if (hold != null) tag.putByteArray("Hold", hold.saveBytes())
        return tag
    }

    override fun forget(level: ServerLevel, bodyId: Long) = GreatChains.forgetLink(level, bodyId)

    override fun restore(level: ServerLevel, record: BodyRecord): Long? {
        val hold = GreatChainLinkHold.fromBytes(record.hold.getByteArray("Hold"))
        if (!GreatChainLinkHold.isReadable(hold)) return null
        return GreatChains.restoreLink(level, record.position, record.rotation, hold)
    }

    /** The whole record is rebuilt, its staples are in physics, and its joints have the current link mode. */
    override fun isReady(level: ServerLevel, bodyId: Long): Boolean = GreatChains.isLinkReady(level, bodyId)
}
