package org.shipwrights.enderkinesis.block.forge;

import net.minecraft.server.level.ServerLevel;

public final class ChunkTickPlatformImpl {
    private ChunkTickPlatformImpl() {}

    public static boolean forcedTicks(ServerLevel level, long chunkPos) {
        return level.getChunkSource().chunkMap.getDistanceManager().shouldForceTicks(chunkPos);
    }
}
