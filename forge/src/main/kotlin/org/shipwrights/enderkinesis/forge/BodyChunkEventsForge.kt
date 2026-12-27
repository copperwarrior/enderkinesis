package org.shipwrights.enderkinesis.forge

import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.chunk.LevelChunk
import net.minecraftforge.common.MinecraftForge
import net.minecraftforge.event.level.ChunkEvent
import net.minecraftforge.eventbus.api.EventPriority
import org.shipwrights.enderkinesis.body.onBodyChunkLoaded
import org.shipwrights.enderkinesis.body.onBodyChunkUnloaded
import java.util.function.Consumer

// Forge also fires these on the client and for proto chunks; only full server chunks count.
fun registerBodyChunkEventsForge() {
    MinecraftForge.EVENT_BUS.addListener(EventPriority.NORMAL, false, ChunkEvent.Load::class.java, Consumer { event ->
        val level = event.level as? ServerLevel ?: return@Consumer
        if (event.chunk is LevelChunk) level.onBodyChunkLoaded(event.chunk.pos)
    })
    MinecraftForge.EVENT_BUS.addListener(EventPriority.NORMAL, false, ChunkEvent.Unload::class.java, Consumer { event ->
        val level = event.level as? ServerLevel ?: return@Consumer
        if (event.chunk is LevelChunk) level.onBodyChunkUnloaded(event.chunk.pos)
    })
}
