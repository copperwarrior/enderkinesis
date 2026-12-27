// TEMPORARY checklist GameTests: delete when the set is signed off
package org.shipwrights.enderkinesis.gametest.mixin;

import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTestServer;
import net.minecraft.server.WorldLoader;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.levelgen.WorldDimensions;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * GameTestServer.create bakes the flat preset with an empty LEVEL_STEM registry, so datapack dimensions (Ygann) never
 * load. Bake with the datapack's stems, as a new world does. Only the checklist runner lists this mixin in its snapshot,
 * so the build-loop runs keep their world. method_40377 is the create lambda; the gametest run uses dev names.
 */
@Mixin(GameTestServer.class)
public abstract class GameTestServerDatapackDimensionsMixin {
    @Redirect(
        method = "method_40377",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/levelgen/WorldDimensions;bake(Lnet/minecraft/core/Registry;)Lnet/minecraft/world/level/levelgen/WorldDimensions$Complete;"),
        remap = false
    )
    private static WorldDimensions.Complete enderkinesis$bakeWithDatapackStems(
        WorldDimensions dimensions, Registry<LevelStem> empty, LevelSettings settings, WorldLoader.DataLoadContext context
    ) {
        return dimensions.bake(context.datapackDimensions().registryOrThrow(Registries.LEVEL_STEM));
    }
}
