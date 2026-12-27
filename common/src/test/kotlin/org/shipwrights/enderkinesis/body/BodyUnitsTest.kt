package org.shipwrights.enderkinesis.body

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongArrayList
import net.minecraft.nbt.CompoundTag
import net.minecraft.world.level.ChunkPos
import org.joml.Quaterniond
import org.joml.Vector3d
import org.shipwrights.enderkinesis.teleport.putShipLink

class BodyUnitsTest : FunSpec({

    val sim = 10
    fun players(vararg chunks: Long) = LongArrayList().also { list -> for (chunk in chunks) list.add(chunk) }
    fun c(x: Int, z: Int) = ChunkPos.asLong(x, z)

    /** One unit's state as BodyUnits decides it, from player chunks only; [links] are the far ends' chunks. */
    fun stateOf(members: LongArray, players: LongArrayList, live: Boolean = true, links: LongArray = LongArray(0)): UnitState? {
        val near = unitNear(members.minOf { nearestPlayerDistance(it, players) }, sim, live)
        val blocked = !near && links.any { end ->
            val endNear = unitNear(nearestPlayerDistance(end, players), sim, live = false)
            jointBlocksStore(7L, inThisUnit = false, inAnyUnit = true, otherStatic = false, otherNear = endNear)
        }
        return unitState(members.size, near, blocked, waking = false, joinedOutside = false)
    }

    test("a waking unit stays pinned unless a member is joined outside") {
        unitState(2, near = true, storeBlocked = false, waking = true, joinedOutside = false) shouldBe UnitState.WAKING
        unitState(2, near = true, storeBlocked = false, waking = true, joinedOutside = true) shouldBe UnitState.ACTIVE
    }

    test("a near live unit with a stored record of its key stays pinned until the record wakes") {
        unitState(4, near = true, storeBlocked = false, waking = false, joinedOutside = false, recordStored = true) shouldBe UnitState.WAKING
        unitState(4, near = false, storeBlocked = true, waking = true, joinedOutside = true, recordStored = true) shouldBe UnitState.WAKING
        unitState(4, near = false, storeBlocked = false, waking = false, joinedOutside = false, recordStored = true) shouldBe UnitState.STORED
    }

    test("held own flags survive a save and load, and each join takes its flag one time") {
        val bodies = Long2BooleanOpenHashMap().also { it.put(1L, false) }
        val ships = Long2BooleanOpenHashMap().also { it.put(2L, true) }
        val saved = StoredBodies().also { it.putShutdownHeld("dim", bodies, ships) }.save(CompoundTag())
        val loaded = StoredBodies.load(saved)
        loaded.takeShutdownHeldBody("dim", 1L) shouldBe false
        loaded.takeShutdownHeldShip("dim", 2L) shouldBe true
        loaded.takeShutdownHeldBody("dim", 1L) shouldBe null
        loaded.takeShutdownHeldBody("other", 1L) shouldBe null
    }

    test("a unit whose chunks only its own tickets load is stored") {
        // Loaded or ticking chunks are no input: with no player near, the unit stores.
        stateOf(longArrayOf(c(500, 500), c(501, 500)), players(c(0, 0))) shouldBe UnitState.STORED
        stateOf(longArrayOf(c(500, 500)), players()) shouldBe UnitState.STORED
    }

    test("a unit chained to a far ship of a near unit is stored; the near unit's tickets do not keep it") {
        val player = players(c(0, 0))
        val unitA = longArrayOf(c(2, 0), c(40, 0))
        val shipOfA = c(40, 0)
        val unitB = longArrayOf(c(42, 0))
        stateOf(unitA, player) shouldBe UnitState.ACTIVE
        stateOf(unitB, player, links = longArrayOf(shipOfA)) shouldBe UnitState.STORED
    }

    test("a chain of three clusters with no player near all store") {
        val player = players(c(-1000, -1000))
        val a = longArrayOf(c(0, 0))
        val b = longArrayOf(c(3, 0))
        val d = longArrayOf(c(6, 0))
        stateOf(a, player, links = b) shouldBe UnitState.STORED
        stateOf(b, player, links = a + d) shouldBe UnitState.STORED
        stateOf(d, player, links = b) shouldBe UnitState.STORED
    }

    test("a joint to a moving body outside every unit blocks the pin") {
        jointBlocksHold(other = 7L, inThisUnit = false, inAnyUnit = false, otherStatic = false) shouldBe true
    }

    test("a joint to a body of another unit blocks the pin, static or not") {
        jointBlocksHold(other = 7L, inThisUnit = false, inAnyUnit = true, otherStatic = true) shouldBe true
        jointBlocksHold(other = 7L, inThisUnit = false, inAnyUnit = true, otherStatic = false) shouldBe true
    }

    test("a joint inside the unit, to the world, to a static fixture or to an unloaded body does not block") {
        jointBlocksHold(other = 7L, inThisUnit = true, inAnyUnit = true, otherStatic = false) shouldBe false
        jointBlocksHold(other = null, inThisUnit = false, inAnyUnit = false, otherStatic = null) shouldBe false
        jointBlocksHold(other = 7L, inThisUnit = false, inAnyUnit = false, otherStatic = true) shouldBe false
        jointBlocksHold(other = 7L, inThisUnit = false, inAnyUnit = true, otherStatic = null) shouldBe false
    }

    val record = BodyRecord(
        kind = "orb",
        hostShipId = 42L,
        position = Vector3d(1.5, -2.0, 300.25),
        rotation = Quaterniond().rotateY(0.7),
        velocity = Vector3d(0.1, 0.2, 0.3),
        angularVelocity = Vector3d(-1.0, 0.0, 2.0),
        scale = Vector3d(1.0, 2.0, 3.0),
        isStatic = true,
        hold = CompoundTag().also { it.putDouble("Ax", 9.0) },
        fixed = true,
    )

    test("a body record survives a tag round trip") {
        val back = record.toTag().toBodyRecord()!!
        back.kind shouldBe record.kind
        back.hostShipId shouldBe record.hostShipId
        back.position shouldBe record.position
        back.rotation shouldBe record.rotation
        back.velocity shouldBe record.velocity
        back.angularVelocity shouldBe record.angularVelocity
        back.scale shouldBe record.scale
        back.isStatic shouldBe true
        back.fixed shouldBe true
        back.hold.getDouble("Ax") shouldBe 9.0
    }

    test("a stored unit survives a tag round trip") {
        val unit = StoredUnit("orb:7", longArrayOf(ChunkPos.asLong(1, 2)), listOf(record), longArrayOf(5L, 6L), booleanArrayOf(false, true))
        val back = unit.toTag().toStoredUnit()!!
        back.key shouldBe "orb:7"
        back.chunks.toList() shouldBe unit.chunks.toList()
        back.ships.toList() shouldBe listOf(5L, 6L)
        back.shipStatic.toList() shouldBe listOf(false, true)
        back.records.size shouldBe 1
        back.records[0].position shouldBe record.position
    }

    test("a held member gets its own flag back when it leaves") {
        staticOnLeave(fixedStatic = null, held = true, ownStatic = false) shouldBe false
    }

    test("a chain or vine to a dynamic ship outside the unit near a player blocks the store") {
        val links = Long2ObjectOpenHashMap<LongArrayList>()
        putShipLink(links, 15L, 121L)
        val other = links.get(15L)!!.getLong(0)
        other shouldBe 121L
        val blocked = jointBlocksStore(other, inThisUnit = false, inAnyUnit = false, otherStatic = false, otherNear = true)
        unitState(1, near = false, storeBlocked = blocked, waking = false, joinedOutside = false) shouldBe UnitState.ACTIVE
    }
})
