// Client gas jets run only on the client game thread.
package org.shipwrights.enderkinesis.client

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.network.FriendlyByteBuf
import org.shipwrights.enderkinesis.spell.FreeParcels
import org.shipwrights.enderkinesis.spell.GasFree
import org.shipwrights.enderkinesis.spell.GasFreeParcels
import org.shipwrights.enderkinesis.spell.GasJetEmitter
import org.shipwrights.enderkinesis.spell.GasJetSim
import org.shipwrights.enderkinesis.spell.GasJetTuning
import org.shipwrights.enderkinesis.spell.GasKind
import org.shipwrights.enderkinesis.spell.JetTarget
import org.shipwrights.enderkinesis.spell.JET_CHANNELS
import org.shipwrights.enderkinesis.spell.jetChannel

object GasJetClient {
    // Client thread only. The list gives a no-allocation walk for the per-frame line build.
    private val byId = Array(JET_CHANNELS) { Long2ObjectOpenHashMap<GasJetEmitter>() }
    internal val emitters = ArrayList<GasJetEmitter>()
    private var now = 0L
    private const val EXPIRE_TICKS = 3 * GasJetTuning.RESEND_EVERY
    // One holder for each kind; it is in [emitters] only while it has parcels, so the jet render draws them.
    private val freeHolders = Array(GasKind.entries.size) { k ->
        GasJetEmitter(Long.MIN_VALUE + k, GasKind.entries[k], 0L, free = true).also { it.active = false }
    }
    private val freePools = Array(freeHolders.size) { FreeParcels(freeHolders[it].parcels) }
    private val freeListed = BooleanArray(freeHolders.size)

    /** The wire entries of one free gas packet; mass 0 is a gone parcel. */
    class FreeBatch private constructor(val n: Int) {
        val id = IntArray(n); val kind = IntArray(n); val held = FloatArray(n)
        val x = DoubleArray(n); val y = DoubleArray(n); val z = DoubleArray(n)
        val vx = FloatArray(n); val vy = FloatArray(n); val vz = FloatArray(n); val r = FloatArray(n)

        companion object {
            fun read(buf: FriendlyByteBuf): FreeBatch {
                val n = buf.readVarInt()
                require(n in 0..GasFreeParcels.MAX_ENTRIES) { "free gas entries $n" }
                val b = FreeBatch(n)
                for (i in 0 until n) {
                    b.id[i] = buf.readVarInt(); b.kind[i] = buf.readUnsignedByte().toInt(); b.held[i] = buf.readFloat()
                    if (b.held[i] <= 0f) continue
                    b.x[i] = buf.readDouble(); b.y[i] = buf.readDouble(); b.z[i] = buf.readDouble()
                    b.vx[i] = buf.readFloat(); b.vy[i] = buf.readFloat(); b.vz[i] = buf.readFloat(); b.r[i] = buf.readFloat()
                }
                return b
            }
        }
    }

    fun receivedFree(b: FreeBatch) {
        for (n in 0 until b.n) {
            val k = b.kind[n]
            if (k !in freePools.indices) continue
            val pool = freePools[k]
            val i = pool.indexOf(b.id[n])
            if (b.held[n] <= 0f) {
                if (i >= 0) pool.removeAt(i)
                continue
            }
            val x = b.x[n]; val y = b.y[n]; val z = b.z[n]
            val vx = b.vx[n].toDouble(); val vy = b.vy[n].toDouble(); val vz = b.vz[n].toDouble(); val r = b.r[n].toDouble()
            if (i >= 0) pool.set(i, x, y, z, vx, vy, vz, r, b.held[n])
            else if (!pool.full) pool.add(b.id[n], x, y, z, vx, vy, vz, r, b.held[n])
        }
        for (k in freePools.indices) listFree(k)
    }

    private fun listFree(k: Int) {
        val e = freeHolders[k]
        val ps = e.parcels
        val want = ps.n > 0
        if (want) { e.px = ps.x[0]; e.py = ps.y[0]; e.pz = ps.z[0] }
        if (want == freeListed[k]) return
        freeListed[k] = want
        if (want) emitters.add(e) else emitters.remove(e)
    }

    // The server runs the same drift; inside the build height it gives the gas to the cells, which it syncs.
    private fun tickFree(level: ClientLevel, k: Int) {
        val pool = freePools[k]
        val ps = pool.p
        var i = ps.n - 1
        while (i >= 0) {
            if (!GasFree.outside(level, ps.y[i]) || !GasFree.drift(GasKind.entries[k], ps, i)) pool.removeAt(i)
            i--
        }
        listFree(k)
    }

    @Suppress("LongParameterList") // The wire state of an emitter.
    fun received(
        id: Long, kind: GasKind, hand: Boolean, stop: Boolean, frame: Long, px: Double, py: Double, pz: Double,
        dx: Double, dy: Double, dz: Double, strength: Float, parcelMass: Float, start: Long, seed: Long, target: JetTarget? = null,
    ) {
        val map = byId[jetChannel(kind, hand)]
        var e = map.get(id)
        if (stop) { e?.active = false; return }
        if (e == null) {
            e = GasJetEmitter(id, kind, seed, hand)
            map.put(id, e)
            emitters.add(e)
        }
        if (!e.active || e.startTick != start) { e.active = true; e.carry = 0f }
        e.startTick = start
        e.frame = frame; e.px = px; e.py = py; e.pz = pz; e.dx = dx; e.dy = dy; e.dz = dz
        e.strength = strength
        e.parcelMass = parcelMass
        e.target = target
        e.lastHeld = now
    }

    fun reset() {
        for (map in byId) map.clear()
        emitters.clear()
        for (pool in freePools) pool.clear()
        freeListed.fill(false)
    }

    fun isEmpty(kind: GasKind): Boolean {
        for (i in emitters.indices) if (emitters[i].kind == kind) return false
        return true
    }

    fun tick(level: ClientLevel) {
        now++
        var i = emitters.size - 1
        while (i >= 0) {
            val e = emitters[i]
            if (e.free) {
                i--
                continue
            }
            if (e.active && now - e.lastHeld > EXPIRE_TICKS) e.active = false
            GasJetSim.tick(level, e, null)
            if (!e.active && e.parcels.n == 0) {
                byId[jetChannel(e.kind, e.hand)].remove(e.id)
                emitters.removeAt(i)
            }
            i--
        }
        for (k in freePools.indices) tickFree(level, k)
    }
}
