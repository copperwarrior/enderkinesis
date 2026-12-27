package org.shipwrights.enderkinesis.client

import net.minecraft.world.phys.HitResult

/** The attack-key hook for mineable VS bodies. Each kind of body adds one [Picker]; the first that takes the hit wins. */
object BodyMiningClient {

    interface Picker {
        /** True when [hit] is this picker's body and it sent the mine packet; [start] is a new press of the attack key. */
        fun tryMine(hit: HitResult?, start: Boolean): Boolean

        /** The attack key is up: stop the mining that is in progress. */
        fun release()
    }

    // Client thread only; pickers are added at client init.
    private val pickers = ArrayList<Picker>()

    fun add(picker: Picker) {
        pickers.add(picker)
    }

    @JvmStatic
    fun tryMine(hit: HitResult?, start: Boolean): Boolean {
        for (i in pickers.indices) if (pickers[i].tryMine(hit, start)) return true
        return false
    }

    @JvmStatic
    fun release() {
        for (i in pickers.indices) pickers[i].release()
    }
}
