package org.shipwrights.enderkinesis.mixin;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.client.Minecraft;
import net.minecraft.core.SectionPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.SectionStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

// POI-OFFTHREAD-DEBUG: temporary. Finds what corrupts SectionStorage.dirty (the LongLinkedOpenHashSet AIOOBE at stopServer):
// a call off the server thread, or a call nested inside writeColumn, which removes from dirty.
// Applies only under -Denderkinesis.volumeBench=true.
@Mixin(SectionStorage.class)
public abstract class SectionStorageBenchPoiCheckMixin {
    @Unique
    private static final int enderkinesis$MAX_REPORTS = 5;
    @Unique
    private static final Set<String> enderkinesis$reportedKinds = ConcurrentHashMap.newKeySet();
    @Unique
    private static final AtomicInteger enderkinesis$reports = new AtomicInteger();
    // Server thread only; an off-thread writeColumn is reported before it changes this.
    @Unique
    private int enderkinesis$writeDepth;

    @Inject(method = "setDirty(J)V", at = @At("HEAD"))
    private void enderkinesis$setDirty(long sectionKey, CallbackInfo ci) {
        enderkinesis$check("setDirty", "section " + SectionPos.of(sectionKey), true);
    }

    @Inject(method = "getOrLoad(J)Ljava/util/Optional;", at = @At("HEAD"))
    private void enderkinesis$getOrLoad(long sectionKey, CallbackInfoReturnable<?> cir) {
        enderkinesis$check("getOrLoad", "section " + SectionPos.of(sectionKey), true);
    }

    @Inject(method = "getOrCreate(J)Ljava/lang/Object;", at = @At("HEAD"))
    private void enderkinesis$getOrCreate(long sectionKey, CallbackInfoReturnable<?> cir) {
        enderkinesis$check("getOrCreate", "section " + SectionPos.of(sectionKey), true);
    }

    @Inject(method = "readColumn(Lnet/minecraft/world/level/ChunkPos;)V", at = @At("HEAD"))
    private void enderkinesis$readColumn(ChunkPos pos, CallbackInfo ci) {
        enderkinesis$check("readColumn", "chunk " + pos, true);
    }

    @Inject(
        method = "readColumn(Lnet/minecraft/world/level/ChunkPos;Lcom/mojang/serialization/DynamicOps;Ljava/lang/Object;)V",
        at = @At("HEAD")
    )
    private void enderkinesis$readColumnData(ChunkPos pos, com.mojang.serialization.DynamicOps<?> ops, Object data, CallbackInfo ci) {
        enderkinesis$check("readColumn(data)", "chunk " + pos, true);
    }

    @Inject(method = "flush(Lnet/minecraft/world/level/ChunkPos;)V", at = @At("HEAD"))
    private void enderkinesis$flush(ChunkPos pos, CallbackInfo ci) {
        enderkinesis$check("flush", "chunk " + pos, true);
    }

    @Inject(method = "tick(Ljava/util/function/BooleanSupplier;)V", at = @At("HEAD"))
    private void enderkinesis$tick(java.util.function.BooleanSupplier haveTime, CallbackInfo ci) {
        enderkinesis$check("tick", "-", true);
    }

    @Inject(method = "writeColumn(Lnet/minecraft/world/level/ChunkPos;)V", at = @At("HEAD"))
    private void enderkinesis$writeColumnStart(ChunkPos pos, CallbackInfo ci) {
        enderkinesis$check("writeColumn", "chunk " + pos, true);
        enderkinesis$writeDepth++;
    }

    @Inject(method = "writeColumn(Lnet/minecraft/world/level/ChunkPos;)V", at = @At("RETURN"))
    private void enderkinesis$writeColumnEnd(ChunkPos pos, CallbackInfo ci) {
        enderkinesis$writeDepth--;
    }

    @Unique
    private void enderkinesis$check(String method, String where, boolean checkNesting) {
        if (enderkinesis$reports.get() >= enderkinesis$MAX_REPORTS) return;
        MinecraftServer server = Minecraft.getInstance().getSingleplayerServer();
        if (server == null) return;
        String kind;
        if (!server.isSameThread()) {
            kind = "off server thread: " + method;
        } else if (checkNesting && enderkinesis$writeDepth > 0) {
            kind = "inside writeColumn: " + method;
        } else {
            return;
        }
        if (!enderkinesis$reportedKinds.add(kind) || enderkinesis$reports.incrementAndGet() > enderkinesis$MAX_REPORTS) return;
        enderkinesis$write(server, kind, where);
    }

    @Unique
    private void enderkinesis$write(MinecraftServer server, String kind, String where) {
        String dimension = "unknown";
        for (ServerLevel level : server.getAllLevels()) {
            if ((Object) level.getPoiManager() == (Object) this) dimension = level.dimension().location().toString();
        }
        StringWriter stack = new StringWriter();
        new Throwable(kind).printStackTrace(new PrintWriter(stack));
        String report = "== " + kind
            + "\nthread: " + Thread.currentThread().getName()
            + "\nat: " + where
            + "\nstorage: " + getClass().getName()
            + "\ndimension: " + dimension
            + "\n\n" + stack + "\n";
        // The first report of a run replaces the last run's file.
        boolean first = enderkinesis$reports.get() == 1;
        try {
            Files.writeString(
                Minecraft.getInstance().gameDirectory.toPath().resolve("bench-poi-offthread.txt"), report, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                first ? StandardOpenOption.TRUNCATE_EXISTING : StandardOpenOption.APPEND
            );
        } catch (IOException ignored) {
            // The bench runs without log lines; a missing file means no report.
        }
    }
}
