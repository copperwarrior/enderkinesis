package org.shipwrights.enderkinesis.block;

import dev.architectury.injectables.annotations.ExpectPlatform;
import net.minecraft.server.level.ServerLevel;

public final class ChunkTickPlatform {
    private ChunkTickPlatform() {}

    /** Forge also random-ticks chunks that a ticking forced ticket holds, with no player near. */
    @ExpectPlatform
    public static boolean forcedTicks(ServerLevel level, long chunkPos) {
        throw new AssertionError();
    }
}
