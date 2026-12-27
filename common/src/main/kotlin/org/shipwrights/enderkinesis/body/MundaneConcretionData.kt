package org.shipwrights.enderkinesis.body

import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonValue
import com.fasterxml.jackson.databind.JsonNode
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongArrayList
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import java.io.ByteArrayInputStream
import java.io.DataInput
import java.io.DataInputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import net.minecraft.nbt.Tag
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.saveddata.SavedData
import org.joml.Quaterniond
import org.joml.Vector3d
import org.joml.Vector3dc
import org.shipwrights.enderkinesis.physics.AttachmentIo

/** The id of no ship: a concretion in world stone, or a free one. VS ship ids are not negative. */
const val NO_SHIP: Long = -1L

/**
 * The saved state of one concretion, kept by VS2 as an attachment of its body. The record cannot outlive or miss its body.
 * The server thread writes; the physics thread reads [hostShipId] and [free].
 */
class MundaneConcretionHold {
    /** The ship whose stone holds the concretion, or [NO_SHIP] for world stone. */
    @Volatile var hostShipId: Long = NO_SHIP

    @Volatile var free: Boolean = false

    /** True for a fragment concretion: any solid block holds it, not only [MundaneConcretions.HOSTS]. */
    @Volatile var anyHost: Boolean = false

    /** Body centre and turn in the host frame: the world, or [hostShipId]'s shipyard. Unused when [free]. Server thread only. */
    val inHost = Vector3d()
    val inHostRot = Quaterniond()

    /** The concretion's own unit, for world stone, a free lump, or a ship that is not one of our fragments. */
    var selfKey: String = "concretion:" + UUID.randomUUID()

    /** The unit it loads with now: [selfKey], or the unit of its fragment ship. Server thread only. */
    var unitKey: String = selfKey

    @JsonValue
    fun saveBytes(): ByteArray = AttachmentIo.encode { output ->
        output.writeInt(FORMAT)
        output.writeLong(hostShipId)
        output.writeBoolean(free)
        output.writeBoolean(anyHost)
        output.writeDouble(inHost.x)
        output.writeDouble(inHost.y)
        output.writeDouble(inHost.z)
        output.writeDouble(inHostRot.x)
        output.writeDouble(inHostRot.y)
        output.writeDouble(inHostRot.z)
        output.writeDouble(inHostRot.w)
        output.writeUTF(selfKey)
        output.writeUTF(unitKey)
    }

    companion object {
        private const val FORMAT = 2

        /** The hold from [saveBytes]; a bad array gives a free lump. */
        fun fromBytes(bytes: ByteArray): MundaneConcretionHold = read(DataInputStream(ByteArrayInputStream(bytes)))

        @JvmStatic
        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        fun fromSave(node: JsonNode): MundaneConcretionHold =
            AttachmentIo.decode(node, MundaneConcretionHold::class.java, ::unreadable, ::read)

        // A lump with no readable host is set free: it never sticks at the origin of a frame it does not know.
        private fun unreadable() = MundaneConcretionHold().apply { free = true }

        private fun read(input: DataInput): MundaneConcretionHold = try {
            require(input.readInt() == FORMAT) { "unknown format" }
            MundaneConcretionHold().apply {
                hostShipId = input.readLong()
                free = input.readBoolean()
                anyHost = input.readBoolean()
                inHost.set(input.readDouble(), input.readDouble(), input.readDouble())
                inHostRot.set(input.readDouble(), input.readDouble(), input.readDouble(), input.readDouble()).normalize()
                selfKey = input.readUTF()
                unitKey = input.readUTF()
            }
        } catch (e: IOException) {
            AttachmentIo.warnDropped(MundaneConcretionHold::class.java, e)
            unreadable()
        } catch (e: IllegalArgumentException) {
            AttachmentIo.warnDropped(MundaneConcretionHold::class.java, e)
            unreadable()
        }
    }
}

/** An entity push for the physics thread: world impulse and its point as an offset from the body centre. */
class ConcretionPush(val impulse: Vector3dc, val offset: Vector3dc)

/** One live concretion: its saved [hold] and the session state. VS2's body list rebuilds it on each load. */
class MundaneConcretionData(val bodyId: Long, val dimId: String, val hold: MundaneConcretionHold) {
    var hostShipId: Long
        get() = hold.hostShipId
        set(value) {
            hold.hostShipId = value
        }

    var free: Boolean
        get() = hold.free
        set(value) {
            hold.free = value
        }

    val anyHost: Boolean get() = hold.anyHost

    var unitKey: String
        get() = hold.unitKey
        set(value) {
            hold.unitKey = value
        }

    val inHost: Vector3d get() = hold.inHost
    val inHostRot: Quaterniond get() = hold.inHostRot

    // Server thread only; transient, VS2 does not keep these joints across a reload.
    var jointId: Int? = null

    /** The weld that VS carries through a jump. It becomes [jointId] when physics in the new dimension has it. */
    var carriedJointId: Int? = null
    var jointPending = false
    var mined = 0f
    var lastHitTick = NEVER

    /** The ship that physics now ignores for this body's contacts. Physics thread only. */
    @Volatile var collisionOffWith: Long = NO_SHIP

    private val push = AtomicReference<ConcretionPush?>()

    /** Keeps the strongest push until the next physics tick, so many contacts in one tick give one push. */
    fun offerPush(next: ConcretionPush) {
        push.accumulateAndGet(next) { old, offered ->
            when {
                offered == null -> old
                old == null || offered.impulse.lengthSquared() > old.impulse.lengthSquared() -> offered
                else -> old
            }
        }
    }

    /** Physics thread. */
    fun takePush(): ConcretionPush? = push.getAndSet(null)

    fun clearPush() = push.set(null)

    companion object {
        const val NEVER = Long.MIN_VALUE
    }
}

/** A concretion that worldgen placed but that has no body yet. */
class PendingConcretion(val originCell: Long, val x: Double, val y: Double, val z: Double, val rotation: Quaterniond) {
    fun save(): CompoundTag = CompoundTag().apply {
        putLong("Cell", originCell)
        putDouble("X", x)
        putDouble("Y", y)
        putDouble("Z", z)
        putDouble("Qx", rotation.x)
        putDouble("Qy", rotation.y)
        putDouble("Qz", rotation.z)
        putDouble("Qw", rotation.w)
    }

    companion object {
        fun load(tag: CompoundTag) = PendingConcretion(
            tag.getLong("Cell"), tag.getDouble("X"), tag.getDouble("Y"), tag.getDouble("Z"),
            Quaterniond(tag.getDouble("Qx"), tag.getDouble("Qy"), tag.getDouble("Qz"), tag.getDouble("Qw")).normalize(),
        )
    }
}

/** Per-level store of the worldgen spawns not yet made, and every worldgen cell used. No body exists for these yet. */
class MundaneConcretionSavedData : SavedData() {
    val pending: MutableList<PendingConcretion> = ArrayList()

    /** A chunk that generates again after a crash must not give a second concretion. Only unsaved chunks need it. */
    private val usedCells = LongOpenHashSet()

    // Not saved: rebuilt from usedCells on load.
    private val cellsByChunk = Long2ObjectOpenHashMap<LongArrayList>()

    /** True when worldgen cell [cell] gave no concretion before; it then counts as used. */
    fun useCell(cell: Long): Boolean {
        if (!usedCells.add(cell)) return false
        index(cell)
        setDirty()
        return true
    }

    /** Drops the used cells of [chunks] (ChunkPos longs): those chunks are on disk with their features, so they never generate again. */
    fun pruneSaved(chunks: LongOpenHashSet) {
        var pruned = false
        val it = chunks.iterator()
        while (it.hasNext()) {
            val cells = cellsByChunk.remove(it.nextLong()) ?: continue
            for (i in 0 until cells.size) usedCells.remove(cells.getLong(i))
            pruned = true
        }
        if (pruned) setDirty()
    }

    private fun index(cell: Long) {
        val chunk = ChunkPos.asLong(SectionPos.blockToSectionCoord(BlockPos.getX(cell)), SectionPos.blockToSectionCoord(BlockPos.getZ(cell)))
        var cells = cellsByChunk.get(chunk)
        if (cells == null) {
            cells = LongArrayList(1)
            cellsByChunk.put(chunk, cells)
        }
        cells.add(cell)
    }

    override fun save(tag: CompoundTag): CompoundTag {
        tag.put(PENDING, ListTag().apply { for (spawn in pending) add(spawn.save()) })
        tag.putLongArray(USED, usedCells.toLongArray())
        return tag
    }

    companion object {
        private const val KEY = "enderkinesis_mundane_concretions"
        private const val PENDING = "Pending"
        private const val USED = "UsedCells"

        fun get(level: ServerLevel): MundaneConcretionSavedData =
            level.dataStorage.computeIfAbsent(::load, ::MundaneConcretionSavedData, KEY)

        /** No file is made for a level without concretions. */
        fun getIfPresent(level: ServerLevel): MundaneConcretionSavedData? = level.dataStorage.get(::load, KEY)

        private fun load(tag: CompoundTag): MundaneConcretionSavedData {
            val out = MundaneConcretionSavedData()
            for (node in tag.getList(PENDING, Tag.TAG_COMPOUND.toInt())) out.pending.add(PendingConcretion.load(node as CompoundTag))
            for (cell in tag.getLongArray(USED)) if (out.usedCells.add(cell)) out.index(cell)
            return out
        }
    }
}
