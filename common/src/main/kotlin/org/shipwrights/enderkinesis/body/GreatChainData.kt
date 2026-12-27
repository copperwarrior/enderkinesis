package org.shipwrights.enderkinesis.body

import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonValue
import com.fasterxml.jackson.databind.JsonNode
import java.io.ByteArrayInputStream
import java.io.DataInput
import java.io.DataInputStream
import java.io.DataOutput
import java.io.IOException
import net.minecraft.core.BlockPos
import org.shipwrights.enderkinesis.physics.AttachmentIo

/** An anchor block: [pos] is a world pos when [shipId] is [NO_SHIP], else a shipyard pos of that ship. */
data class GreatChainAnchorRef(val shipId: Long, val pos: BlockPos) {
    companion object {
        /** A free end writes a false flag and nothing else. */
        fun write(output: DataOutput, ref: GreatChainAnchorRef?) {
            output.writeBoolean(ref != null)
            if (ref == null) return
            output.writeLong(ref.shipId)
            output.writeLong(ref.pos.asLong())
        }

        fun read(input: DataInput): GreatChainAnchorRef? =
            if (input.readBoolean()) GreatChainAnchorRef(input.readLong(), BlockPos.of(input.readLong())) else null
    }
}

/**
 * The saved place of one link in its chain, kept by VS2 as an attachment of the link body. Each link holds the
 * whole chain record, so the chain comes back from its links. [chainId] is the first link's body id. A null anchor
 * is a free end.
 */
class GreatChainLinkHold(
    val chainId: Long,
    val index: Int,
    val count: Int,
    val anchorA: GreatChainAnchorRef?,
    val anchorB: GreatChainAnchorRef?,
    /** The body unit of the chain; stable across reloads, unlike [chainId]. */
    val unitKey: String,
) {
    @JsonValue
    fun saveBytes(): ByteArray = AttachmentIo.encode { output ->
        output.writeInt(FORMAT)
        output.writeLong(chainId)
        output.writeInt(index)
        output.writeInt(count)
        GreatChainAnchorRef.write(output, anchorA)
        GreatChainAnchorRef.write(output, anchorB)
        output.writeUTF(unitKey)
    }

    companion object {
        private const val FORMAT = 3

        /** A link with no readable record belongs to no chain; the post-load sweep deletes it. */
        private const val NO_CHAIN = Long.MIN_VALUE

        /**
         * The hold of an anchor's staple body. It is never readable, so the post-load sweep deletes the body;
         * the chains make their staple bodies again.
         */
        fun forStaple(): GreatChainLinkHold = unreadable()

        fun isReadable(hold: GreatChainLinkHold): Boolean =
            hold.chainId != NO_CHAIN && hold.count in 1..GREAT_CHAIN_MAX_LINKS && hold.index in 0 until hold.count

        @JvmStatic
        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        fun fromSave(node: JsonNode): GreatChainLinkHold =
            AttachmentIo.decode(node, GreatChainLinkHold::class.java, ::unreadable, ::read)

        /** The hold from [saveBytes]; a bad array gives an unreadable hold. */
        fun fromBytes(bytes: ByteArray): GreatChainLinkHold = read(DataInputStream(ByteArrayInputStream(bytes)))

        private fun unreadable() = GreatChainLinkHold(NO_CHAIN, 0, 0, null, null, "")

        private fun read(input: DataInput): GreatChainLinkHold = try {
            require(input.readInt() == FORMAT) { "unknown format" }
            GreatChainLinkHold(
                input.readLong(), input.readInt(), input.readInt(),
                GreatChainAnchorRef.read(input), GreatChainAnchorRef.read(input), input.readUTF(),
            )
        } catch (e: IOException) {
            AttachmentIo.warnDropped(GreatChainLinkHold::class.java, e)
            unreadable()
        } catch (e: IllegalArgumentException) {
            AttachmentIo.warnDropped(GreatChainLinkHold::class.java, e)
            unreadable()
        }
    }
}

/** One live chain. VS2's body list rebuilds it on each load. Fields say which thread owns them. */
class GreatChainData(
    val chainId: Long,
    /** Body ids in chain order. */
    val linkIds: LongArray,
    val anchorA: GreatChainAnchorRef?,
    val anchorB: GreatChainAnchorRef?,
    /** Game thread only: true while the links are held static. New and loaded links start static. */
    var frozen: Boolean,
    val unitKey: String,
) {
    /** Game thread only: the redstone in the links, made when a signal first reaches the chain. */
    var signal: GreatChainSignalLine? = null

    /** Game thread only: the signal ticker has this record in its list. */
    var signalActive = false

    /** Game thread only: ticks until the next shift. */
    var signalCountdown = 0

    /** Game thread only: the unit was ACTIVE at the last review. */
    var active = false

    /** Game thread writes: true while every link, both anchors and their terrain are loaded. */
    @Volatile
    var wantJoints = false

    /** Game thread writes, before [wantJoints]: the anchor hooks for the anchor joints. */
    @Volatile
    var hooks: GreatChainHooks? = null

    /** Physics thread writes: every link and both staple bodies are in the physics world, so the links may move. */
    @Volatile
    var inPhysics = false

    /** Game thread writes: a newer record replaced this one, or its links are gone. */
    @Volatile
    var removed = false

    /** Physics thread only. Safety joints: anchor A to link 0, link i to link i + 1, last link to anchor B. */
    val jointIds = IntArray(linkIds.size + 1) { NO_JOINT }

    /** Physics thread only: every joint slot that can be filled is filled, so the per-step check is skipped. */
    var jointsReady = false

    /** Physics thread only: collision between links i and i + 2 is off. */
    var pairsOff = false

    /** Physics thread only: collision between links i and i + 2 is known to be on. */
    var pairsOn = false

    /** Physics thread only. The D6 stand-ins for the neighbour contacts, in the slots of [jointIds]. */
    val d6Ids = IntArray(linkIds.size + 1) { NO_JOINT }

    /** Physics thread only: the link mode whose joints and collision state are all in place, or null. */
    var appliedMode: GreatChainLinkMode? = null

    /** Physics thread writes: the joints of the current link mode are in place and the staples are in physics. */
    @Volatile
    var physicsReady = false

    companion object {
        const val NO_JOINT = -1
    }
}
