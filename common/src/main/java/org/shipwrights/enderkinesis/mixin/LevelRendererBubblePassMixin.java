package org.shipwrights.enderkinesis.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import org.joml.Matrix4f;
import org.shipwrights.enderkinesis.client.CloakBufferSource;
import org.shipwrights.enderkinesis.client.CloakedParticleBuffer;
import org.shipwrights.enderkinesis.client.CloakingMixinSupport;
import org.shipwrights.enderkinesis.client.ConcealmentBubbleRenderer;
import org.shipwrights.enderkinesis.client.ConcealmentPostEffect;
import org.shipwrights.enderkinesis.client.ConcealmentShipFB;
import org.shipwrights.enderkinesis.client.OrbBeamLineRenderer;
import org.shipwrights.enderkinesis.client.OrbBeamLineRenderType;
import org.shipwrights.enderkinesis.client.OrbLinkVolume;
import org.shipwrights.enderkinesis.client.BlackSunVolume;
import org.shipwrights.enderkinesis.client.GasFieldClient;
import org.shipwrights.enderkinesis.client.SpellCloakVolume;
import org.shipwrights.enderkinesis.client.SpellCubeFx;
import org.shipwrights.enderkinesis.client.StillpointGlowVolume;
import org.shipwrights.enderkinesis.client.WillfaerFlameVolume;
import org.shipwrights.enderkinesis.client.AbyssDepthVolume;
import org.shipwrights.enderkinesis.client.IncantationConeVolume;
import org.shipwrights.enderkinesis.client.NameEaterGlowTrail;
import org.shipwrights.enderkinesis.client.OarscribeGlyphLight;
import org.shipwrights.enderkinesis.client.ScryingClient;
import org.shipwrights.enderkinesis.client.SselithEclipseGlow;
import org.shipwrights.enderkinesis.client.SselithVoidFog;
import org.shipwrights.enderkinesis.client.WohlonFogWisps;
import org.shipwrights.enderkinesis.client.WohlonPortalVisuals;
import org.shipwrights.enderkinesis.client.WohlonTreeGhost;
import org.shipwrights.enderkinesis.client.HeartOfTheWildTendrils;
import org.shipwrights.enderkinesis.client.FountainOfBlessingDome;
import org.shipwrights.enderkinesis.client.FountainOfBlessingVolume;
import org.shipwrights.enderkinesis.client.WeatheringFog;
import org.shipwrights.enderkinesis.client.GrandStaffClient;
import org.shipwrights.enderkinesis.client.GrandStaffDecayClient;
import org.shipwrights.enderkinesis.client.GrandStaffDreadClient;
import org.shipwrights.enderkinesis.client.WohlonRitualTendrils;
import org.shipwrights.enderkinesis.client.WohlonRitePedestalVisuals;
import org.shipwrights.enderkinesis.client.WohlonStaffGhost;
import org.shipwrights.enderkinesis.client.SureibjinDistanceBlur;
import org.shipwrights.enderkinesis.client.SureibjinDreamVignette;
import org.shipwrights.enderkinesis.client.SureibjinWaterFilm;
import org.shipwrights.enderkinesis.client.TomeSummonOverlay;
import org.shipwrights.enderkinesis.client.volume.VolumeLayer;
import org.shipwrights.enderkinesis.client.profile.GpuZones;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * End-of-world-render TAIL hook for our refraction effects.
 *
 * <p>Two responsibilities, in order:
 * <ol>
 *   <li>Populate side framebuffers for the cloak: flush cloaked entities and
 *       particles into the ship FB, draw the bubble ellipsoids into the mask FB.
 *       TAIL is correct because the main depth buffer must contain ALL world
 *       geometry (solid + cutout + entities + translucent) so the bubble's
 *       depth test (LEQUAL against shared depth) accurately occludes against
 *       everything in front of it.</li>
 *   <li>Dispatch the three refraction passes (concealment, scrying,
 *       tome-summon) via {@link org.shipwrights.enderkinesis.client.RefractionPass}.
 *       Each pass is gated internally on its own "active" condition so this
 *       inject is essentially free when none of the effects are running. Same
 *       frame moment vanilla's {@code PostChain} dispatches from — we just
 *       drive a direct fullscreen quad instead because {@code PostChain.process}
 *       doesn't land its output on screen under the Prism Flatpak Mesa GL
 *       extension on gfx1201 (see commit ca4195e for the PostChain-based
 *       predecessor).</li>
 * </ol>
 */
@Mixin(LevelRenderer.class)
public abstract class LevelRendererBubblePassMixin {

    /** Reset ConcealmentShipFB's per-frame flags BEFORE any ship rendering /
     *  cloak event fires. Has to live on renderLevel's HEAD rather than on
     *  VS2's `shipsStartRendering*` events because the Sodium variant of that
     *  event fires per-pass (SOLID / CUTOUT / TRANSLUCENT), not once per frame —
     *  so using it as the reset point wipes accumulated SOLID-pass ship pixels
     *  the moment CUTOUT pass starts. */
    @Inject(method = "renderLevel", at = @At("HEAD"))
    private void enderkinesis$beginCloakFrame(
        PoseStack poseStack, float partialTick, long nanoTime, boolean renderBlockOutline,
        Camera camera, GameRenderer gameRenderer, LightTexture lightTexture, Matrix4f projectionMatrix,
        CallbackInfo ci
    ) {
        ConcealmentShipFB.INSTANCE.beginFrame();
    }

    @Inject(method = "renderLevel", at = @At("TAIL"))
    private void enderkinesis$endOfWorldRefraction(
        PoseStack poseStack, float partialTick, long nanoTime, boolean renderBlockOutline,
        Camera camera, GameRenderer gameRenderer, LightTexture lightTexture, Matrix4f projectionMatrix,
        CallbackInfo ci
    ) {
        // Cloaked entities (vertex data accumulated in CloakBufferSource via the
        // EntityRenderDispatcher swap) → side FB. Must run BEFORE the bubble
        // pass writes the mask so the bubble's LEQUAL depth test sees cloaked
        // entities in the shared main depth.
        GpuZones.effectsAtTail.begin();
        GpuZones.cloakFlush.begin();
        CloakBufferSource.flushToShipFB();

        // Cloaked particles captured by ParticleEngineCloaking*Mixin earlier in the frame,
        // replayed here against the side FB. Flush point must match entities — flushing
        // from ParticleEngine.render's RETURN produces no visible side-FB pixels (cause
        // unidentified).
        CloakedParticleBuffer.flushToShipFB(poseStack, lightTexture, camera, partialTick);
        GpuZones.cloakFlush.end();

        GpuZones.concealmentBubbles.begin();
        ConcealmentBubbleRenderer.renderBubbles(camera, projectionMatrix);
        GpuZones.concealmentBubbles.end();

        // Orb-network beams anchored to cloaked ships routed their cloaked subset
        // into a separate bin during AFTER_TRANSLUCENT. Emit those bins now using
        // the BEAM_LINE_CONCEALED render type, whose output-state shard binds
        // [ConcealmentShipFB] at flush time — so the refraction shader picks them
        // up alongside the cloaked ship blocks instead of the additive blend
        // brightening the world behind the cloak.
        //
        // The lattice ocean mesh deliberately stays on main FB: the refraction
        // shader's `background = mainFB(originalUV)` path preserves it at full
        // intensity through the cloak transition. Routing it through the concealed
        // FB instead made it inherit the ship's fade-out curve and read as dim.
        if (CloakingMixinSupport.isAnyShipConcealed()) {
            GpuZones.concealedBeams.begin();
            ConcealmentShipFB.INSTANCE.copyMainDepth();   // no-op if already done this frame
            MultiBufferSource.BufferSource bufferSource = Minecraft.getInstance().renderBuffers().bufferSource();
            double camX = camera.getPosition().x;
            double camY = camera.getPosition().y;
            double camZ = camera.getPosition().z;
            OrbBeamLineRenderer.INSTANCE.renderConcealed(poseStack, bufferSource, camX, camY, camZ, partialTick);
            bufferSource.endBatch(OrbBeamLineRenderType.INSTANCE.getBEAM_LINE_CONCEALED());
            GpuZones.concealedBeams.end();
        }

        GpuZones.sureibjinWaterFilm.begin();
        SureibjinWaterFilm.render(poseStack, camera, partialTick);
        GpuZones.sureibjinWaterFilm.end();

        // Before the fog, so the fog covers far beams.
        GpuZones.orbLinkVolume.begin();
        OrbLinkVolume.render(poseStack, projectionMatrix, camera);
        GpuZones.orbLinkVolume.end();
        GpuZones.oarscribeGlyphLight.begin();
        OarscribeGlyphLight.render(poseStack, projectionMatrix, camera, partialTick);
        GpuZones.oarscribeGlyphLight.end();
        GpuZones.incantationCone.begin();
        IncantationConeVolume.render(poseStack, projectionMatrix, camera, partialTick);
        GpuZones.incantationCone.end();
        GpuZones.nameEaterGlowTrail.begin();
        NameEaterGlowTrail.render(poseStack, projectionMatrix, camera, partialTick);
        GpuZones.nameEaterGlowTrail.end();
        GpuZones.abyssDepthVolume.begin();
        AbyssDepthVolume.render(poseStack, projectionMatrix, camera, partialTick);
        GpuZones.abyssDepthVolume.end();
        GpuZones.gasField.begin();
        GasFieldClient.render(poseStack, projectionMatrix, camera);
        GpuZones.gasField.end();
        GpuZones.spellCloakVolume.begin();
        SpellCloakVolume.render(poseStack, projectionMatrix, camera);
        GpuZones.spellCloakVolume.end();
        GpuZones.blackSunVolume.begin();
        BlackSunVolume.render(poseStack, projectionMatrix, camera);
        GpuZones.blackSunVolume.end();
        GpuZones.stillpointGlow.begin();
        StillpointGlowVolume.render(poseStack, projectionMatrix, camera);
        GpuZones.stillpointGlow.end();
        SpellCubeFx.captureView(poseStack, projectionMatrix, camera);

        // Before the fog, like the orb links.
        GpuZones.eclipseGlow.begin();
        SselithEclipseGlow.render(poseStack, projectionMatrix, camera, partialTick);
        GpuZones.eclipseGlow.end();
        GpuZones.willfaerFlame.begin();
        WillfaerFlameVolume.render(poseStack, projectionMatrix, camera);
        GpuZones.willfaerFlame.end();
        GpuZones.heartFog.begin();
        WohlonPortalVisuals.render(poseStack, projectionMatrix, camera);
        GpuZones.heartFog.end();
        GpuZones.ritualTendrils.begin();
        WohlonRitualTendrils.render(poseStack, projectionMatrix, camera);
        GpuZones.ritualTendrils.end();
        GpuZones.ritePedestal.begin();
        WohlonRitePedestalVisuals.render(poseStack, projectionMatrix, camera);
        GpuZones.ritePedestal.end();
        GpuZones.staffGhost.begin();
        WohlonStaffGhost.render(poseStack, projectionMatrix, camera);
        GpuZones.staffGhost.end();
        GpuZones.heartTendrils.begin();
        HeartOfTheWildTendrils.render(poseStack, projectionMatrix, camera);
        GpuZones.heartTendrils.end();
        GpuZones.grandStaffs.begin();
        GrandStaffClient.render(poseStack, projectionMatrix, camera);
        GrandStaffDreadClient.render(poseStack, projectionMatrix, camera);
        GrandStaffDecayClient.render(poseStack, projectionMatrix, camera);
        GpuZones.grandStaffs.end();
        // The tendril and staff ghost run must composite under the dome.
        VolumeLayer.INSTANCE.flush(Minecraft.getInstance().getMainRenderTarget());
        // The dome goes after the water murk, and the upwelling's mist over the dome.
        GpuZones.fountainDome.begin();
        FountainOfBlessingDome.render(poseStack, camera);
        GpuZones.fountainDome.end();
        GpuZones.fountainVolume.begin();
        FountainOfBlessingVolume.render(poseStack, projectionMatrix, camera);
        GpuZones.fountainVolume.end();
        GpuZones.weatheringFog.begin();
        WeatheringFog.render(poseStack, projectionMatrix, camera);
        GpuZones.weatheringFog.end();
        GpuZones.treeGhost.begin();
        WohlonTreeGhost.render(poseStack, projectionMatrix, camera);
        GpuZones.treeGhost.end();
        // The fog wisps draw straight over main and must go over the tree ghost.
        VolumeLayer.INSTANCE.flush(Minecraft.getInstance().getMainRenderTarget());
        GpuZones.fogWisps.begin();
        WohlonFogWisps.render(poseStack, projectionMatrix, camera);
        GpuZones.fogWisps.end();
        // The distance blur reads main colour, so the wisp run must land on main first.
        VolumeLayer.INSTANCE.flush(Minecraft.getInstance().getMainRenderTarget());
        GpuZones.distanceBlur.begin();
        SureibjinDistanceBlur.render(poseStack, projectionMatrix, camera);
        GpuZones.distanceBlur.end();

        // World-space fog goes under the screen-space overlays below.
        GpuZones.voidFog.begin();
        SselithVoidFog.render(poseStack, projectionMatrix, camera, partialTick);
        GpuZones.voidFog.end();
        VolumeLayer.INSTANCE.flush(Minecraft.getInstance().getMainRenderTarget());

        // Each renderRefraction call is a no-op when its effect isn't active.
        // Order: concealment first so scrying/tome-summon see the refracted
        // composite if they're stacked on top of a cloaked view.
        GpuZones.refractionPasses.begin();
        ConcealmentPostEffect.renderRefraction();
        ScryingClient.renderRefraction();
        TomeSummonOverlay.renderRefraction(partialTick);
        GpuZones.refractionPasses.end();
        GpuZones.dreamVignette.begin();
        SureibjinDreamVignette.render();
        GpuZones.dreamVignette.end();
        GpuZones.effectsAtTail.end();
    }
}
