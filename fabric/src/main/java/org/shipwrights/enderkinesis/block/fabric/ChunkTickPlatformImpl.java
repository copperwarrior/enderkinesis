package org.shipwrights.enderkinesis.block.fabric;

import net.minecraft.server.level.ServerLevel;

public final class ChunkTickPlatformImpl {
    private ChunkTickPlatformImpl() {}

    public static boolean forcedTicks(ServerLevel level, long chunkPos) {
        return false;
    }
}
