package org.shipwrights.enderkinesis.body

import it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import net.minecraft.nbt.LongArrayTag
import net.minecraft.nbt.Tag
import net.minecraft.resources.ResourceKey
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.Level
import net.minecraft.world.level.saveddata.SavedData
import org.joml.Quaterniond
import org.joml.Quaterniondc
import org.joml.Vector3d
import org.joml.Vector3dc
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.bodies.ServerVsBody
import org.valkyrienskies.core.api.event.RegisteredListener
import org.valkyrienskies.core.api.util.PhysTickOnly
import org.valkyrienskies.mod.api.vsApi
import java.util.concurrent.ConcurrentHashMap

/**
 * One kind of native body that a unit can store. [restore] makes the body static at the record pose (world frame)
 * and indexes it the same way as a VS restore. [forget] drops the body from the kind's index before the delete.
 */
interface BodyCodec {
    val kind: String

    fun save(level: ServerLevel, body: ServerVsBody): CompoundTag

    fun forget(level: ServerLevel, bodyId: Long)

    /** [forget] for a body that the caller deletes in the same tick; VS2 then drops the body's joints itself. */
    fun forgetDeleted(level: ServerLevel, bodyId: Long) = forget(level, bodyId)

    fun restore(level: ServerLevel, record: BodyRecord): Long?

    fun isReady(level: ServerLevel, bodyId: Long): Boolean = true
}

/** Add each kind's codec here. Immutable, so no thread can see a partial list. */
val BODY_CODECS: List<BodyCodec> = listOf(OrbCodec, GamylanCageCodec, GreatChainLinkCodec, MundaneConcretionCodec)

private val CODECS_BY_KIND: Map<String, BodyCodec> = BODY_CODECS.associateBy { it.kind }

fun codecOf(kind: String): BodyCodec? = CODECS_BY_KIND[kind]

/**
 * [isStatic] is the body's own flag, not the pinned flag; [fixed] keeps it as the member's fixed flag after a wake.
 * With a host ship, the saved pose is in the shipyard frame.
 */
class BodyRecord(
    val kind: String,
    val hostShipId: Long,
    val position: Vector3dc,
    val rotation: Quaterniondc,
    val velocity: Vector3dc,
    val angularVelocity: Vector3dc,
    val scale: Vector3dc,
    val isStatic: Boolean,
    val hold: CompoundTag,
    val fixed: Boolean = false,
)

fun BodyRecord.toTag(): CompoundTag = CompoundTag().also {
    it.putString("Kind", kind)
    it.putLong("Host", hostShipId)
    it.putVector("Pos", position)
    it.putDouble("Rx", rotation.x())
    it.putDouble("Ry", rotation.y())
    it.putDouble("Rz", rotation.z())
    it.putDouble("Rw", rotation.w())
    it.putVector("Vel", velocity)
    it.putVector("Ang", angularVelocity)
    it.putVector("Scale", scale)
    it.putBoolean("Static", isStatic)
    it.putBoolean("Fixed", fixed)
    it.put("Hold", hold.copy())
}

fun CompoundTag.toBodyRecord(): BodyRecord? {
    val kind = getString("Kind")
    if (kind.isEmpty()) return null
    return BodyRecord(
        kind = kind,
        hostShipId = getLong("Host"),
        position = getVector("Pos"),
        rotation = Quaterniond(getDouble("Rx"), getDouble("Ry"), getDouble("Rz"), getDouble("Rw")),
        velocity = getVector("Vel"),
        angularVelocity = getVector("Ang"),
        scale = getVector("Scale"),
        isStatic = getBoolean("Static"),
        hold = getCompound("Hold"),
        fixed = getBoolean("Fixed"),
    )
}

/** [ships] are ship members: VS keeps them, so they get no record, but they join again on wake with [shipStatic]. */
class StoredUnit(
    val key: String,
    val chunks: LongArray,
    val records: List<BodyRecord>,
    val ships: LongArray,
    val shipStatic: BooleanArray,
)

fun StoredUnit.toTag(): CompoundTag = CompoundTag().also {
    it.putString("Key", key)
    it.put("Chunks", LongArrayTag(chunks))
    it.put("Ships", LongArrayTag(ships))
    it.putByteArray("ShipStatic", ByteArray(shipStatic.size) { i -> if (shipStatic[i]) 1 else 0 })
    val list = ListTag()
    for (record in records) list.add(record.toTag())
    it.put("Records", list)
}

fun CompoundTag.toStoredUnit(): StoredUnit? {
    val key = getString("Key")
    if (key.isEmpty()) return null
    val list = getList("Records", Tag.TAG_COMPOUND.toInt())
    val records = ArrayList<BodyRecord>(list.size)
    for (i in 0 until list.size) list.getCompound(i).toBodyRecord()?.let(records::add)
    val ships = getLongArray("Ships")
    val flags = getByteArray("ShipStatic")
    return StoredUnit(key, getLongArray("Chunks"), records, ships, BooleanArray(ships.size) { flags.getOrElse(it) { 0 } != 0.toByte() })
}

/** Unit keys by world chunk. One index for live units and one for stored units, in each dimension. */
class ChunkUnitIndex {
    private val byChunk = Long2ObjectOpenHashMap<MutableSet<String>>()
    private val chunksByUnit = HashMap<String, LongArray>()

    fun put(unitKey: String, chunks: LongArray) {
        val old = chunksByUnit[unitKey]
        if (old != null && old.contentEquals(chunks)) return
        remove(unitKey)
        chunksByUnit[unitKey] = chunks
        for (chunk in chunks) {
            var keys = byChunk.get(chunk)
            if (keys == null) {
                keys = HashSet(2)
                byChunk.put(chunk, keys)
            }
            keys.add(unitKey)
        }
    }

    fun remove(unitKey: String) {
        val chunks = chunksByUnit.remove(unitKey) ?: return
        for (chunk in chunks) {
            val keys = byChunk.get(chunk) ?: continue
            keys.remove(unitKey)
            if (keys.isEmpty()) byChunk.remove(chunk)
        }
    }

    fun unitsAt(chunk: Long): Set<String> = byChunk.get(chunk) ?: emptySet()

    fun chunksOf(unitKey: String): LongArray? = chunksByUnit[unitKey]

    fun isEmpty(): Boolean = chunksByUnit.isEmpty()
}

/** Physics readiness of one wake. The physics thread sets [inPhysics]; the game thread reads it. */
class Wake(val ids: LongArray) {
    @Volatile
    var inPhysics: Boolean = false
}

/**
 * Records of the STORED units of every dimension, in OVERWORLD data storage. It also owns the runtime [BodyUnits]
 * of each level, so their life is the server's life and no static holds them.
 */
class StoredBodies : SavedData() {

    private val units = HashMap<String, HashMap<String, StoredUnit>>()
    private val indexes = HashMap<String, ChunkUnitIndex>()

    private val runtime = HashMap<ResourceKey<Level>, BodyUnits>()

    // Own static flags of the members held at the last save, by dimension, then body or ship id; each join takes its own.
    private val heldBodies = HashMap<String, Long2BooleanOpenHashMap>()
    private val heldShips = HashMap<String, Long2BooleanOpenHashMap>()

    // Keyed by VS dimension id; the physics thread reads it.
    private val waking = ConcurrentHashMap<String, MutableSet<Wake>>()
    private var physicsListener: RegisteredListener? = null

    // Landing: ids not yet seen in physics, then ids seen (stamp -1 until the game thread stamps a tick). By VS dimension.
    private val young = ConcurrentHashMap<String, MutableSet<Long>>()
    private val landed = ConcurrentHashMap<String, ConcurrentHashMap<Long, Long>>()

    var closed: Boolean = false
        private set

    fun unitsOf(level: ServerLevel): BodyUnits = runtime.getOrPut(level.dimension()) { BodyUnits(level, this) }

    fun put(dimension: String, unit: StoredUnit) {
        units.getOrPut(dimension) { HashMap() }[unit.key] = unit
        indexes.getOrPut(dimension) { ChunkUnitIndex() }.put(unit.key, unit.chunks)
        setDirty()
    }

    fun take(dimension: String, unitKey: String): StoredUnit? {
        val unit = units[dimension]?.remove(unitKey) ?: return null
        indexes[dimension]?.remove(unitKey)
        setDirty()
        return unit
    }

    fun get(dimension: String, unitKey: String): StoredUnit? = units[dimension]?.get(unitKey)

    fun unitsAt(dimension: String, chunk: Long): Set<String> = indexes[dimension]?.unitsAt(chunk) ?: emptySet()

    fun forEachStored(dimension: String, action: (StoredUnit) -> Unit) {
        units[dimension]?.values?.forEach(action)
    }

    /** Merges, so a flag from the last stop that no member took yet survives a stop before the joins. */
    fun putShutdownHeld(dimension: String, bodies: Long2BooleanOpenHashMap, ships: Long2BooleanOpenHashMap) {
        heldBodies.getOrPut(dimension) { Long2BooleanOpenHashMap() }.putAll(bodies)
        heldShips.getOrPut(dimension) { Long2BooleanOpenHashMap() }.putAll(ships)
        setDirty()
    }

    /** The own flag of a body that the last stop held, one time. Null when the stop did not hold it. */
    fun takeShutdownHeldBody(dimension: String, bodyId: Long): Boolean? = heldBodies[dimension].take(bodyId)

    fun takeShutdownHeldShip(dimension: String, shipId: Long): Boolean? = heldShips[dimension].take(shipId)

    /** After the post-load joins, a flag left over belongs to a body that is gone. */
    fun clearShutdownHeld(dimension: String) {
        val bodies = heldBodies.remove(dimension)
        val ships = heldShips.remove(dimension)
        if (bodies != null || ships != null) setDirty()
    }

    private fun Long2BooleanOpenHashMap?.take(id: Long): Boolean? {
        if (this == null || !containsKey(id)) return null
        val own = get(id)
        remove(id)
        setDirty()
        return own
    }

    fun addWake(vsDimension: String, wake: Wake) {
        ensurePhysicsListener()
        waking.computeIfAbsent(vsDimension) { ConcurrentHashMap.newKeySet() }.add(wake)
    }

    fun removeWake(vsDimension: String, wake: Wake) {
        waking[vsDimension]?.remove(wake)
    }

    @OptIn(PhysTickOnly::class, VsBeta::class)
    private fun ensurePhysicsListener() {
        if (physicsListener != null || closed) return
        physicsListener = vsApi.physTickEvent.on { event, _ ->
            val physLevel = event.world
            val fresh = young[physLevel.dimension]
            if (fresh != null && fresh.isNotEmpty()) {
                val seen = landed.computeIfAbsent(physLevel.dimension) { ConcurrentHashMap() }
                for (id in fresh) {
                    if (physLevel.getBodyById(id) == null) continue
                    seen[id] = UNSTAMPED
                    fresh.remove(id)
                }
            }
            val wakes = waking[physLevel.dimension] ?: return@on
            if (wakes.isEmpty()) return@on
            for (wake in wakes) {
                if (!wake.inPhysics) wake.inPhysics = wake.ids.all { physLevel.getBodyById(it) != null }
            }
        }
    }

    fun markCreated(vsDimension: String, bodyId: Long) {
        ensurePhysicsListener()
        young.computeIfAbsent(vsDimension) { ConcurrentHashMap.newKeySet() }.add(bodyId)
    }

    /** True when the physics thread has seen the body and one game tick has passed since, or when it was never marked. */
    fun isLanded(vsDimension: String, bodyId: Long): Boolean =
        young[vsDimension]?.contains(bodyId) != true && landed[vsDimension]?.containsKey(bodyId) != true

    /** Game thread, each tick: the first tick stamps a landed body, the next one forgets it. */
    fun stepLanded(vsDimension: String, gameTime: Long) {
        val seen = landed[vsDimension] ?: return
        if (seen.isEmpty()) return
        val it = seen.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.value == UNSTAMPED) e.setValue(gameTime) else if (gameTime > e.value) it.remove()
        }
    }

    /** A body deleted before it landed will never land. */
    fun forgetLanding(vsDimension: String, bodyId: Long) {
        young[vsDimension]?.remove(bodyId)
        landed[vsDimension]?.remove(bodyId)
    }

    fun close() {
        closed = true
        physicsListener?.unregister()
        physicsListener = null
        waking.clear()
        young.clear()
        landed.clear()
        runtime.clear()
    }

    override fun save(tag: CompoundTag): CompoundTag {
        val dims = CompoundTag()
        for ((dimension, byKey) in units) {
            val list = ListTag()
            for (unit in byKey.values) list.add(unit.toTag())
            dims.put(dimension, list)
        }
        tag.put("Dimensions", dims)
        // Every save, not only the stop, carries the live holds: a crash after an autosave must not read a pin as own.
        val bodies = heldBodies.deepCopy()
        val ships = heldShips.deepCopy()
        for (live in runtime.values) live.putHeld(bodies, ships)
        tag.put("HeldBodies", bodies.toTag())
        tag.put("HeldShips", ships.toTag())
        return tag
    }

    companion object {
        private const val SAVE_KEY = "enderkinesis_stored_bodies"
        private const val UNSTAMPED = -1L

        fun load(tag: CompoundTag): StoredBodies {
            val out = StoredBodies()
            val dims = tag.getCompound("Dimensions")
            for (dimension in dims.allKeys) {
                val list = dims.getList(dimension, Tag.TAG_COMPOUND.toInt())
                for (i in 0 until list.size) list.getCompound(i).toStoredUnit()?.let { out.put(dimension, it) }
            }
            out.heldBodies.putAll(tag.getCompound("HeldBodies").toHeldMaps())
            out.heldShips.putAll(tag.getCompound("HeldShips").toHeldMaps())
            out.setDirty(false)
            return out
        }

        fun of(server: MinecraftServer): StoredBodies =
            server.overworld().dataStorage.computeIfAbsent(::load, ::StoredBodies, SAVE_KEY)
    }
}

val MinecraftServer.storedBodies: StoredBodies get() = StoredBodies.of(this)

/** A larger unit stays live, so no wake restores more bodies than this in one tick. */
internal const val MAX_RECORDS_PER_UNIT = 4096

private fun HashMap<String, Long2BooleanOpenHashMap>.deepCopy(): HashMap<String, Long2BooleanOpenHashMap> =
    HashMap<String, Long2BooleanOpenHashMap>(size).also { out -> for ((dimension, flags) in this) out[dimension] = Long2BooleanOpenHashMap(flags) }

/** Adds [id] with its own flag [own] to the held flags of [dimension]. */
internal fun HashMap<String, Long2BooleanOpenHashMap>.putHeldFlag(dimension: String, id: Long, own: Boolean) {
    getOrPut(dimension) { Long2BooleanOpenHashMap() }.put(id, own)
}

private fun HashMap<String, Long2BooleanOpenHashMap>.toTag(): CompoundTag = CompoundTag().also { tag ->
    for ((dimension, flags) in this) {
        if (flags.isEmpty()) continue
        val ids = LongArray(flags.size)
        val own = ByteArray(flags.size)
        var i = 0
        val it = flags.long2BooleanEntrySet().iterator()
        while (it.hasNext()) {
            val e = it.next()
            ids[i] = e.longKey
            own[i++] = if (e.booleanValue) 1 else 0
        }
        tag.put(dimension, CompoundTag().also { it.putLongArray("Ids", ids); it.putByteArray("Own", own) })
    }
}

private fun CompoundTag.toHeldMaps(): Map<String, Long2BooleanOpenHashMap> = allKeys.associateWith { dimension ->
    val entry = getCompound(dimension)
    val ids = entry.getLongArray("Ids")
    val own = entry.getByteArray("Own")
    Long2BooleanOpenHashMap(ids.size).also { map -> for (i in ids.indices) map.put(ids[i], own.getOrElse(i) { 0 } != 0.toByte()) }
}

private fun CompoundTag.putVector(key: String, v: Vector3dc) {
    putDouble(key + "X", v.x())
    putDouble(key + "Y", v.y())
    putDouble(key + "Z", v.z())
}

private fun CompoundTag.getVector(key: String): Vector3d =
    Vector3d(getDouble(key + "X"), getDouble(key + "Y"), getDouble(key + "Z"))
