package org.shipwrights.enderkinesis.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.shaders.Uniform;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexBuffer;
import java.nio.IntBuffer;
import java.util.ArrayList;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.culling.Frustum;
import org.joml.Matrix4f;
import org.lwjgl.PointerBuffer;
import org.shipwrights.enderkinesis.client.ClientShipCloakingState;
import org.shipwrights.enderkinesis.client.CloakingMixinSupport;
import org.shipwrights.enderkinesis.client.ConcealmentShipFB;
import org.shipwrights.enderkinesis.client.ShipFrameShipId;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.objectweb.asm.Opcodes;
import org.valkyrienskies.mod.common.render.batched.ShipBatchRenderer;
import org.valkyrienskies.mod.common.render.batched.ShipMaterialUniforms;
import org.valkyrienskies.mod.common.render.batched.ShipRenderObject;

/** Sends cloaking ships' draws from the batched renderer to {@link ConcealmentShipFB}, so the post-shader can refract them. */
@Mixin(value = ShipBatchRenderer.class, remap = false)
public abstract class ShipBatchRendererCloakingMixin {

    @Shadow @Final private ArrayList<?> drawOrder;

    /**
     * Bring the main FB's depth into the side FB's OWN depth attachment at the
     * start of each layer's per-ship loop: a blit at the first layer, a merge at
     * the later opaque layers. Lets cloaked ships depth-test
     * against current terrain in side FB (so terrain occludes the ship
     * correctly) while their depth WRITES go to side FB depth — main FB depth
     * is never polluted, so cutout terrain, other ships, and translucents
     * render unaffected. Skipped when no ship in drawOrder is cloaking, so
     * non-cloak frames pay nothing.
     */
    @Inject(method = "drawLayer", at = @At("HEAD"), remap = false)
    private void enderkinesis$copyDepthOnLayerStart(
        RenderType renderType, PoseStack poseStack,
        double camX, double camY, double camZ,
        Matrix4f projectionMatrix, Frustum frustum,
        CallbackInfo ci
    ) {
        for (Object obj : drawOrder) {
            if (ClientShipCloakingState.INSTANCE.getProgress(enderkinesis$shipId(obj)) > 0.001f) {
                // Translucent terrain (water, glass) is in the main depth at this layer. A
                // merge then removes each ship pixel behind water, so only the first-layer
                // copy is permitted here.
                if (renderType == RenderType.translucent() || renderType == RenderType.tripwire()) {
                    ConcealmentShipFB.INSTANCE.copyMainDepth();
                } else {
                    ConcealmentShipFB.INSTANCE.mergeMainDepth();
                }
                return;
            }
        }
    }

    // Set while the ship's draws run: each per-ship loop reads its ship's "visible" flag first.
    @Unique private long enderkinesis$drawShipId;

    // ShipFrameData and BatchedShipDrawable are package-private, so they are coerced to Object.
    @WrapOperation(
        method = "prepareFrameData",
        at = @At(
            value = "FIELD",
            target = "Lorg/valkyrienskies/mod/common/render/batched/ShipBatchRenderer$ShipFrameData;drawable:Lorg/valkyrienskies/mod/common/render/batched/BatchedShipDrawable;",
            opcode = Opcodes.PUTFIELD
        ),
        remap = false
    )
    private void enderkinesis$recordFrameShip(@Coerce Object data, @Coerce Object drawable, Operation<Void> original) {
        ((ShipFrameShipId) data).enderkinesis$setShipId(enderkinesis$shipId(drawable));
        original.call(data, drawable);
    }

    @WrapOperation(
        method = {"drawPreparedLayer", "drawPreparedLayerFallbackPass"},
        at = @At(
            value = "FIELD",
            target = "Lorg/valkyrienskies/mod/common/render/batched/ShipBatchRenderer$ShipFrameData;visible:Z",
            opcode = Opcodes.GETFIELD
        ),
        remap = false
    )
    private boolean enderkinesis$trackDrawShip(@Coerce Object data, Operation<Boolean> original) {
        enderkinesis$drawShipId = ((ShipFrameShipId) data).enderkinesis$getShipId();
        return original.call(data);
    }

    @Unique
    private static long enderkinesis$shipId(Object drawable) {
        if (drawable instanceof ShipRenderObject loaded) return loaded.ship.getId();
        return ((DistantShipRenderObjectAccessor) drawable).enderkinesis$getId();
    }

    @WrapOperation(
        method = "drawPreparedLayerFallbackPass",
        at = @At(value = "INVOKE", target = "Lorg/valkyrienskies/mod/common/render/batched/ShipBatchRenderer;drawFallbackSections"),
        remap = false
    )
    private void enderkinesis$redirectCloakingSections(
        ShipBatchRenderer instance, @Coerce Object data, int layer, Uniform chunkOffset, ShipMaterialUniforms uniforms,
        Operation<Void> original
    ) {
        final boolean sideFb = enderkinesis$bindSideFbIfCloaking();
        try {
            original.call(instance, data, layer, chunkOffset, uniforms);
        } finally {
            if (sideFb) Minecraft.getInstance().getMainRenderTarget().bindWrite(true);
        }
    }

    @WrapOperation(
        method = "drawPreparedLayerFallbackPass",
        at = @At(value = "INVOKE", target = "Lorg/valkyrienskies/mod/common/render/batched/ShipBatchRenderer;drawBlendedHull"),
        remap = false
    )
    private void enderkinesis$redirectCloakingBlendedHull(
        ShipBatchRenderer instance, @Coerce Object data, Uniform chunkOffset, ShipMaterialUniforms uniforms,
        Operation<Void> original
    ) {
        final boolean sideFb = enderkinesis$bindSideFbIfCloaking();
        try {
            original.call(instance, data, chunkOffset, uniforms);
        } finally {
            if (sideFb) Minecraft.getInstance().getMainRenderTarget().bindWrite(true);
        }
    }

    @WrapOperation(
        method = {"drawPreparedLayer", "drawPreparedLayerFallbackPass"},
        at = @At(value = "INVOKE", target = "Lorg/valkyrienskies/mod/common/render/batched/ShipLayerArena;drawMulti"),
        remap = false
    )
    private void enderkinesis$redirectCloakingArenaDraw(
        @Coerce Object arena, IntBuffer counts, PointerBuffer indexOffsets, IntBuffer baseVertices, int drawCount,
        Operation<Void> original
    ) {
        final boolean sideFb = enderkinesis$bindSideFbIfCloaking();
        try {
            original.call(arena, counts, indexOffsets, baseVertices, drawCount);
        } finally {
            if (sideFb) Minecraft.getInstance().getMainRenderTarget().bindWrite(true);
        }
    }

    // The @At target is a Minecraft method, so it must be remapped; on Fabric prod "draw" is method_35665.
    @WrapOperation(
        method = {"drawPreparedLayer", "drawPreparedLayerFallbackPass"},
        at = @At(
            value = "INVOKE",
            target = "Lcom/mojang/blaze3d/vertex/VertexBuffer;draw()V",
            remap = true
        ),
        remap = false
    )
    private void enderkinesis$redirectCloakingShipDraw(VertexBuffer instance, Operation<Void> original) {
        final boolean sideFb = enderkinesis$bindSideFbIfCloaking();
        try {
            original.call(instance);
        } finally {
            if (sideFb) Minecraft.getInstance().getMainRenderTarget().bindWrite(true);
        }
    }

    @Unique
    private boolean enderkinesis$bindSideFbIfCloaking() {
        final long shipId = enderkinesis$drawShipId;
        final float progress = ClientShipCloakingState.INSTANCE.getProgress(shipId);
        // Inside its own bubble the ship stays in main FB, so it depth-sorts against entities and hand items.
        if (progress <= 0.001f || CloakingMixinSupport.isCameraInsideBubbleOf(shipId)) return false;
        // The side FB has its own depth, seeded from main depth at drawLayer HEAD, so cloaked
        // writes never reach main depth and overlapping cloaked ships still occlude each other.
        ConcealmentShipFB.INSTANCE.bindForDraw();
        return true;
    }
}
