package org.shipwrights.enderkinesis.client

import dev.architectury.networking.NetworkManager
import org.shipwrights.enderkinesis.dimension.SeaEventPlacement
import org.shipwrights.enderkinesis.dimension.TEAR_POPPED_WORDS
import org.shipwrights.enderkinesis.dimension.TEAR_REGIONS_MAX
import org.shipwrights.enderkinesis.dimension.YgannSeaEvent
import org.shipwrights.enderkinesis.dimension.YgannSeaEventServer
import org.shipwrights.enderkinesis.dimension.YgannTearServer
import org.shipwrights.enderkinesis.dimension.tendril.TENDRIL_COUNT

object YgannSeaEventNetworkClient {

    fun init() {
        NetworkManager.registerReceiver(NetworkManager.Side.S2C, YgannSeaEventServer.STATE_PACKET) { buf, ctx ->
            val event = YgannSeaEvent.entries.getOrNull(buf.readVarInt() - 1)
            val startTick = buf.readVarLong()
            val seed = buf.readLong()
            val placement = if (buf.readBoolean()) {
                SeaEventPlacement().apply {
                    originX = buf.readDouble()
                    originZ = buf.readDouble()
                    axisX = buf.readDouble()
                    axisZ = buf.readDouble()
                }
            } else {
                null
            }
            val count = buf.readVarInt().coerceIn(0, TENDRIL_COUNT)
            val xs = DoubleArray(count)
            val zs = DoubleArray(count)
            val heights = DoubleArray(count)
            for (i in 0 until count) {
                xs[i] = buf.readDouble()
                zs[i] = buf.readDouble()
                heights[i] = buf.readFloat().toDouble()
            }
            val regions = buf.readVarInt().coerceIn(0, TEAR_REGIONS_MAX)
            val regionData = DoubleArray(regions * 4)
            val regionSeeds = LongArray(regions)
            val regionPopped = Array(regions) { LongArray(TEAR_POPPED_WORDS) }
            for (r in 0 until regions) {
                for (k in 0 until 4) regionData[r * 4 + k] = buf.readDouble()
                regionSeeds[r] = buf.readLong()
                for (w in 0 until TEAR_POPPED_WORDS) regionPopped[r][w] = buf.readLong()
            }
            ctx.queue {
                YgannSeaEventClock.schedule(event, startTick, seed, placement)
                YgannTendrilClient.schedule(if (event == YgannSeaEvent.TENDRIL_RISE) seed else null, startTick, xs, zs, heights)
                YgannTearClient.schedule(startTick, regions, regionData, regionSeeds, regionPopped)
            }
        }
        NetworkManager.registerReceiver(NetworkManager.Side.S2C, YgannTearServer.POP_PACKET) { buf, ctx ->
            val startTick = buf.readVarLong()
            val region = buf.readVarInt()
            val tear = buf.readVarInt()
            val popTick = buf.readVarLong()
            ctx.queue { YgannTearClient.pop(startTick, region, tear, popTick) }
        }
    }
}
