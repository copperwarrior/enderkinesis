package org.shipwrights.enderkinesis.client

import com.mojang.blaze3d.platform.GlStateManager
import com.mojang.blaze3d.shaders.BlendMode
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.blaze3d.vertex.BufferBuilder
import com.mojang.blaze3d.vertex.DefaultVertexFormat
import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.Tesselator
import com.mojang.blaze3d.vertex.VertexFormat
import dev.architectury.event.events.client.ClientReloadShadersEvent
import net.minecraft.Util
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.GameRenderer
import net.minecraft.client.renderer.ShaderInstance
import net.minecraft.resources.ResourceLocation
import org.joml.Matrix4f
import org.lwjgl.opengl.GL11
import org.shipwrights.enderkinesis.EnderkinesisMod
import org.shipwrights.enderkinesis.dimension.TICKS_PER_SEC
import org.shipwrights.enderkinesis.dimension.YgannSeaEvent
import org.shipwrights.enderkinesis.dimension.YGANN_EYE_JITTER
import org.shipwrights.enderkinesis.dimension.YGANN_EYE_PRESENCE_BAND
import org.shipwrights.enderkinesis.dimension.YGANN_EYE_SPACING
import org.shipwrights.enderkinesis.dimension.YGANN_SEA_ABOVE_KILL_PLANE
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan
import org.shipwrights.enderkinesis.util.smoothstep
import java.util.function.Supplier

/**
 * Sky-pass lower-hemisphere dome — must be a dome, not a flat plane, because the sky-pass
 * projection's far clip is `renderDistance × 64` (≈768 at 12 chunks), which would slice a
 * horizon-spanning plane into a hard circle. Depth test is off, so only each vertex's screen
 * direction matters; the dome's outer ring sits just below the horizon line.
 *
 * Two layers: a camera-relative backdrop (zero translational parallax, hides the End-sky
 * nebula) plus a world-anchored grid pinned to lattice cells that carries the actual 3D
 * waves — vertices slide past the camera under translation, so the surface flows
 * world-anchored. Each grid vertex's direction is `(gx−camX, (SEA_Y+h)−camY, gz−camZ)`
 * normalised to the dome radius, so crests rise *and* swing outward like real waves.
 *
 * Time base is [Util.getMillis], NOT `level.gameTime` — keeps the swell smooth when the
 * server stutters. No fast chop layer: short-λ waves read as mechanical shimmer at this
 * range. Eyes carpet a hashed world-anchored lattice submerged below the wave plane;
 * tentacles rise from low-eye-density patches and dome-project to the horizon silhouette.
 */
object YgannAbyssWrithingSea {

    private val SEA_TEX: ResourceLocation = EnderkinesisMod.id("textures/environment/ygann_abyss/writhing_mass_sea.png")
    private val EYE_TEX: ResourceLocation = EnderkinesisMod.id("textures/environment/ygann_abyss/writhing_mass_eye.png")


    /** Number of angular slices in the dome. */
    private const val SECTORS: Int = 80

    /** Number of rings from the nadir cap out to the horizon. */
    private const val RINGS: Int = 64

    // The foreshorten depth — how far below the eye the flat sea sits — drives the screen
    // depression of each ring (`θ = atan2(depth, r)`). It is NOT a constant: it tracks the camera's
    // height above the sea's world Y (two blocks above the kill plane, [SEA_ABOVE_KILLPLANE], clamped),
    // so climbing makes the sea recede and descending makes it loom — i.e. the sea is anchored in the
    // world vertically instead of being glued to the camera. Horizontal world-pinning is automatic
    // (the rings sample world `camX/Z + r·dir`). Clamp keeps the look in the good shallow band
    // and avoids degeneracy when the camera passes below the notional level.

    /** Blocks above the void kill plane the sea sits at. The kill plane is `minBuildHeight − 64`
     *  (see `YgannAbyssVoidFade`); the sea is two blocks above it, so a falling player touches the
     *  surface just before the kill plane takes them. Resolved per-frame from the live level's
     *  `minBuildHeight` (which the dimension redirects to the overworld's), so datapack height
     *  overrides carry. The sea is still a depth-disabled backdrop foreshortened to *look* anchored
     *  here, not collidable geometry. */
    private const val SEA_ABOVE_KILLPLANE: Double = YGANN_SEA_ABOVE_KILL_PLANE

    /** Lower bound on the live foreshorten depth (blocks): keeps the swell from crossing the horizon
     *  when the camera nears the surface near death (must exceed the wave amplitude ~17). */
    private const val DEPTH_MIN: Double = 24.0

    /** The depth ceiling is `min(domeRadius × DEPTH_DOME_FRAC, DEPTH_ABS_MAX)`. Tying it to the live
     *  dome radius (rather than a fixed value) keeps the nadir vertex inside the draw radius while
     *  letting the depth — and thus the sea's apparent distance — keep growing with altitude until
     *  very high up; a fixed ceiling clamped at a low y and made the sea follow the camera. The
     *  absolute cap stops the sea flattening to an invisible line at huge render distances. */
    private const val DEPTH_ABS_MAX: Double = 400.0
    private const val DEPTH_DOME_FRAC: Double = 0.9

    /** Innermost flat-plane radius (blocks) — the nadir cap, straight down. */
    private const val RING_INNER_R: Double = 2.5

    /** Screen depression (degrees) of the outermost ring — just shy of the true horizon (0°).
     *  The thin uncovered sliver below it is a few pixels of near-black End sky behind a
     *  near-black sea: invisible. Pushed no smaller to keep horizon texture aliasing in check. */
    private const val HORIZON_DEG: Double = 0.30

    /** Degrees above the horizon over which the sea's alpha feathers from 0 → 1, so its rim
     *  melts into the sky rather than ending on a hard line. */
    private const val HORIZON_FEATHER_DEG: Double = 2.2

    /** Dome draw radius as a fraction of the live far clip plane. Only scales positions
     *  uniformly (angles, UV, waves are all radius-independent), so this just keeps the whole
     *  dome comfortably inside the frustum. */
    private const val DOME_RADIUS_FRAC: Double = 0.72

    /** Hard cap on the dome radius so a very high render distance doesn't push vertices out to
     *  absurd magnitudes (and the attendant float error). Angles are unaffected. */
    private const val DOME_RADIUS_MAX: Double = 2400.0

    /** The far clip plane is `renderDistance(chunks) × this` blocks in 1.20.1
     *  (`GameRenderer.getDepthFar()`). */
    private const val FAR_PLANE_PER_CHUNK: Double = 64.0

    /** Blocks of sea texture per 16×16 tile. */
    private const val TEX_SCALE: Double = 12.0

    //
    // The sea is carpeted with eyes. A world-anchored lattice ([EYE_SPACING]) is thresholded against
    // a smooth VALUE-NOISE density field ([seaEyeDensity]) — not a flat per-cell probability — so the
    // eyes gather into organic clumps and leave voids rather than spreading uniformly. Each present
    // eye is jittered off the grid and blinks on its own phase and rate. Being world-anchored, the
    // field flows past you with the sea (no spawn state, no ticking — recomputed each frame from the
    // hash). The eyes are submerged (drawn behind the translucent waves) and their alpha is
    // compensated for the wave grid's occlusion, so they read at a consistent dim glimmer whether
    // they sit under the near waves or far out on the flat backdrop — covering the whole sea.

    /** Edge length (blocks) of an eye, in flat-sea world units. */
    private const val EYE_SIZE: Double = 4.0

    /** World spacing of the eye lattice (blocks). */
    private const val EYE_SPACING: Double = YGANN_EYE_SPACING

    /** How far an eye is jittered off its lattice point, as a fraction of [EYE_SPACING], so the
     *  field never reads as a regular grid. */
    private const val EYE_JITTER: Double = YGANN_EYE_JITTER

    /** Horizontal radius (blocks) the field covers, and the width over which it feathers out at
     *  that rim. Reaches well past the wavy foreground so eyes carpet the whole visible sea. */
    private const val EYE_FIELD_R: Double = 460.0
    private const val EYE_FIELD_FADE: Double = 120.0


    /** Density band over which an eye fades in/out as the drifting noise crosses its threshold — so
     *  eyes appear and vanish smoothly instead of popping. */
    private const val EYE_PRESENCE_BAND: Double = YGANN_EYE_PRESENCE_BAND

    /** Animation: 4 stacked 16×16 frames (wide-open, open, half, closed). Per-eye phase keeps them
     *  out of lockstep; the frame duration is driven by a smooth noise field (see below). */
    private const val EYE_FRAME_MS: Long = 150L
    private const val EYE_FRAMES: Int = 4

    /** The per-eye blink rate comes from a smooth value-noise field sampled at the eye's position
     *  ([EYE_RATE_NOISE_SCALE] = its wavelength), so the sea has coherent regions of fast- and
     *  slow-blinking eyes rather than uniform-random rates. The noise maps the frame duration
     *  across [EYE_RATE_FAST]×..[EYE_RATE_SLOW]× of [EYE_FRAME_MS]. Sampled time-independently so
     *  each eye's duration is constant and the blink cycle never jumps. */
    private const val EYE_RATE_NOISE_SCALE: Double = 130.0
    private const val EYE_RATE_FAST: Double = 0.45
    private const val EYE_RATE_SLOW: Double = 2.4

    private const val EYE_MAX_ALPHA: Float = 0.9f

    /** Blocks the eyes sit below the sea-level — beneath the waves (larger than the wave amplitude
     *  ~17 so they never poke through a trough). The translucent wave grid drawn in front is what
     *  makes them read as submerged. */
    private const val EYE_SUBMERGE: Double = SEA_EYE_SUBMERGE

    /** Extra half-angle (radians, ~20°) added to the real view cone when culling sky-pass geometry,
     *  so anything at the screen edge is never culled. */
    private const val TENT_CULL_MARGIN: Double = 0.35

    //
    // Sector angles are constant. The ring tables depend on the live foreshorten depth, so they
    // are rebuilt each frame by [buildRingTables]; cheap (RINGS trig ops) and what makes the sea
    // recede/loom with camera altitude.

    private val sectorCos = DoubleArray(SECTORS)
    private val sectorSin = DoubleArray(SECTORS)
    private val ringR = DoubleArray(RINGS)          // flat-plane radius
    private val ringCosTheta = DoubleArray(RINGS)   // cos of screen depression
    private val ringSinTheta = DoubleArray(RINGS)   // sin of screen depression
    private val ringTrueDist = DoubleArray(RINGS)   // sqrt(r² + depth²); ringTrueDist[0]==depth, used in the render guard
    private val ringAlpha = FloatArray(RINGS)       // horizon feather

    /** Live foreshorten depth for the current frame (set in [renderSky]); the vertical drop from
     *  the eye to the notional flat sea, used to build each vertex's displaced world direction. */
    private var seaDepth = 0.0

    // Per-frame off-screen cull (set in [renderSky]). The sky pass draws backdrop/sea/eyes/tentacles a
    // full 360° around the camera, but only the FOV is on screen — so geometry whose direction is
    // outside the view cone is skipped. Everything here is dome-projected (|p| = domeR), so a point is
    // "in the cone" when dot(cullLk, p) ≥ cullCos·domeR. cullCos comes from the real projection matrix.
    private var cullLkX = 0.0
    private var cullLkY = 0.0
    private var cullLkZ = 0.0
    private var cullCos = -1.0
    /** Wider cone for the flat (h = 0) proxy that decides which grid vertices get waves at all. */
    private var flatCullCos = -1.0
    private var flowWander = 0.0

    init {
        for (s in 0 until SECTORS) {
            val a = s.toDouble() / SECTORS * 2.0 * Math.PI
            sectorCos[s] = cos(a)
            sectorSin[s] = sin(a)
        }
    }

    /**
     * (Re)build the ring tables for the given foreshorten [depth]. Ring 0 is the true nadir point
     * (r = 0, straight down): all its sectors collapse to one spot, so the quad band to ring 1
     * degenerates into a triangle fan that *closes the cap* — without it the innermost ring sits
     * a couple of degrees off vertical and leaves a circular hole directly below the player.
     * Rings 1..N-1 are geometric from [RING_INNER_R] out to the horizon radius — dense near the
     * nadir and (in screen-angle terms) near the horizon too, matching real foreshortening.
     */
    private fun buildRingTables(depth: Double) {
        val rMax = depth / tan(Math.toRadians(HORIZON_DEG))
        val growth = Math.pow(rMax / RING_INNER_R, 1.0 / (RINGS - 2))
        var r = RING_INNER_R
        for (i in 0 until RINGS) {
            val rr = when (i) {
                0 -> 0.0
                RINGS - 1 -> rMax
                else -> r
            }
            ringR[i] = rr
            val theta = atan2(depth, rr)   // screen depression, radians
            ringCosTheta[i] = cos(theta)
            ringSinTheta[i] = sin(theta)
            ringTrueDist[i] = sqrt(rr * rr + depth * depth)
            ringAlpha[i] = smoothstep(0.0, HORIZON_FEATHER_DEG, Math.toDegrees(theta)).toFloat()
            if (i >= 1) r *= growth
        }
    }

    private var seaShader: ShaderInstance? = null
    private val seaShaderSupplier: Supplier<ShaderInstance> = Supplier { checkNotNull(seaShader) }
    private val OPAQUE_BLEND = BlendMode()

    internal val view = SeaView()
    private val rippleNames = Array(RIPPLE_MAX) { "Ripple$it" }
    private val pushNames = Array(RIPPLE_MAX) { "Push$it" }
    private val pushRadiusNames = Array(RIPPLE_MAX / 4) { "PushRadius$it" }

    fun init() {
        YgannSeaTentacles.init()
        YgannTearDraw.init()
        YgannSkyDome.init()
        ClientReloadShadersEvent.EVENT.register { provider, sink ->
            sink.registerShader(
                ShaderInstance(
                    namespacedShaderProvider(provider, EnderkinesisMod.MOD_ID),
                    "rendertype_ygann_writhing_sea",
                    DefaultVertexFormat.POSITION_COLOR_TEX,
                ),
            ) { instance -> seaShader = instance }
        }
    }


    fun renderSky(poseStack: PoseStack, partialTick: Float) {
        val mc = Minecraft.getInstance()
        val level = mc.level
        if (level == null || !YgannSky.isShown(level)) {
            YgannSeaEventClock.stop()
            return
        }

        val cam = mc.gameRenderer.mainCamera.position
        // Client wall-clock seconds — smooth regardless of server TPS (see class docs).
        val t = Util.getMillis() / 1000.0

        val farPlane = mc.options.effectiveRenderDistance * FAR_PLANE_PER_CHUNK
        val domeR = (farPlane * DOME_RADIUS_FRAC).coerceAtMost(DOME_RADIUS_MAX)

        // Foreshorten depth tracks camera height above the sea, so the sea is world-anchored
        // vertically (recedes as you climb, looms as you fall to your death) instead of being glued
        // to the eye. The sea sits two blocks above the void kill plane (`minBuildHeight − 64`).
        // The depth ceiling tracks the live dome radius (the nadir vertex must stay inside it) so it
        // only clamps at extreme altitude — a fixed ceiling clamped at a low y and made the sea
        // follow the camera vertically above it.
        val seaWorldY = level.minBuildHeight - 64.0 + SEA_ABOVE_KILLPLANE
        val depthMax = (domeR * DEPTH_DOME_FRAC).coerceAtMost(DEPTH_ABS_MAX)
        val depth = (cam.y - seaWorldY).coerceIn(DEPTH_MIN, depthMax)
        seaDepth = depth
        buildRingTables(depth)

        updateViewCone(mc)
        flowWander = seaFlowWander(t)
        fillView(cam.x, cam.z, depth, domeR, t, mc.options.effectiveRenderDistance)
        // Events run on synced game time, so they pause with the game and line up for all players.
        YgannSeaEventClock.update((level.gameTime + partialTick) / TICKS_PER_SEC, cam.x, cam.z, mc.gameRenderer.mainCamera.yRot)
        YgannSeaEventSounds.tick()
        val tears = YgannSeaEventClock.active == YgannSeaEvent.LANTERN_RISE
        if (tears) YgannTearClient.update(level, cam.x, cam.y, cam.z, seaWorldY)
        YgannTearDraw.preparePools(cam.x, seaWorldY + depth, cam.z)

        RenderSystem.enableBlend()
        RenderSystem.blendFunc(
            GlStateManager.SourceFactor.SRC_ALPHA,
            GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA,
        )
        RenderSystem.depthMask(false)
        RenderSystem.disableCull()
        RenderSystem.disableDepthTest()

        val pose = poseStack.last().pose()
        val sea = seaShader
        sea?.let { setSeaUniforms(it, cam.x, cam.z, depth, t) }
        // Layer order matters: the eyes are drawn BETWEEN the flat backdrop and the wave grid, so
        // the (slightly translucent) waves render in front of them — the eyes are genuinely
        // *submerged*, glimpsed dimly through the dark water rather than sitting on top of it.
        if (sea != null) {
            useSeaShader(sea, BACKDROP_LAYER)
            drawBackdrop(pose, cam.x, cam.z, domeR)
        }
        RenderSystem.setShader { GameRenderer.getPositionColorTexShader() }
        drawEyes(pose, cam.x, cam.z, domeR, t)
        if (tears) {
            drawCueEyes(pose, cam.x, cam.z, domeR, t)
            drawTears(pose, cam.x, cam.y, cam.z, seaWorldY + depth, domeR, over = false)
        }
        if (sea != null) {
            useSeaShader(sea, GRID_LAYER)
            drawForeground(pose, cam.x, cam.z, domeR, t)
        }
        YgannSkyDome.renderOverlay()
        // Tentacles — real animated models, dome-projected here in the sky pass so they reach the
        // horizon like the sea (free of the world far-clip plane).
        YgannSeaTentacles.render(pose, view)
        // The tears test the tentacle depth: one in front draws over a tentacle, one behind stays hidden.
        if (tears) {
            RenderSystem.enableDepthTest()
            RenderSystem.depthFunc(GL11.GL_LEQUAL)
            drawTears(pose, cam.x, cam.y, cam.z, seaWorldY + depth, domeR, over = true)
            RenderSystem.disableDepthTest()
        }
        YgannSeaTentacles.clearSkyDepth()

        // The sea shader leaves its blend as BlendMode.lastApplied; see VolumeComposite.restore.
        OPAQUE_BLEND.apply()
        RenderSystem.enableDepthTest()
        RenderSystem.enableCull()
        RenderSystem.depthMask(true)
        RenderSystem.defaultBlendFunc()
        RenderSystem.disableBlend()
    }

    // View-cone for off-screen culling, from the ACTUAL projection matrix (real FOV incl. aspect +
    // dynamic FOV): tan(hFov/2)=1/m00, tan(vFov/2)=1/m11; the frustum corner is the widest in-view
    // angle. A generous margin ([TENT_CULL_MARGIN]) absorbs animated sway, dynamic-FOV change, and
    // the small per-quad span, so on-screen geometry is never wrongly culled.
    private fun updateViewCone(mc: Minecraft) {
        val proj = RenderSystem.getProjectionMatrix()
        val tanH = 1.0 / Math.abs(proj.m00().toDouble())
        val tanV = 1.0 / Math.abs(proj.m11().toDouble())
        val coneHalf = Math.atan(Math.sqrt(tanH * tanH + tanV * tanV)) + TENT_CULL_MARGIN
        cullCos = Math.cos(coneHalf)
        flatCullCos = Math.cos(coneHalf + FLAT_CULL_EXTRA)
        val look = mc.gameRenderer.mainCamera.lookVector
        cullLkX = look.x().toDouble()
        cullLkY = look.y().toDouble()
        cullLkZ = look.z().toDouble()
    }

    private fun fillView(camX: Double, camZ: Double, depth: Double, domeR: Double, t: Double, renderDistance: Int) {
        view.camX = camX
        view.camZ = camZ
        view.depth = depth
        view.domeR = domeR
        view.t = t
        view.wander = flowWander
        view.lookX = cullLkX
        view.lookY = cullLkY
        view.lookZ = cullLkZ
        view.cullCos = cullCos
        view.renderDistance = renderDistance
    }

    /** Last frame's ring stamps and push bases: the tentacles draw after the grid. */
    private fun setRippleUniforms(sea: ShaderInstance, t: Double) {
        val stamps = YgannSeaTentacles.ripples
        val d = stamps.data
        for (i in 0 until stamps.count) {
            sea.safeGetUniform(rippleNames[i]).set(d[i * 4], d[i * 4 + 1], d[i * 4 + 2], d[i * 4 + 3])
        }
        sea.safeGetUniform("RippleCount").set(stamps.count.toFloat())
        sea.safeGetUniform("RippleNow").set((t - stamps.base).toFloat())
        val pushes = YgannSeaTentacles.pushes
        val p = pushes.data
        for (i in 0 until pushes.count) {
            sea.safeGetUniform(pushNames[i]).set(p[i * 4], p[i * 4 + 1], p[i * 4 + 2], p[i * 4 + 3])
        }
        val r = pushes.shape
        for (j in pushRadiusNames.indices) {
            sea.safeGetUniform(pushRadiusNames[j]).set(r[j * 4], r[j * 4 + 1], r[j * 4 + 2], r[j * 4 + 3])
        }
        sea.safeGetUniform("PushCount").set(pushes.count.toFloat())
    }

    private fun setSeaUniforms(sea: ShaderInstance, camX: Double, camZ: Double, depth: Double, t: Double) {
        sea.safeGetUniform("CamXZ").set(camX.toFloat(), camZ.toFloat())
        sea.safeGetUniform("Depth").set(depth.toFloat())
        sea.safeGetUniform("FlowWander").set(flowWander.toFloat())
        sea.safeGetUniform("SwellDrift").set(seaSwellDriftX(t).toFloat(), seaSwellDriftZ(t).toFloat())
        sea.setSeaEventUniforms(YgannSeaEventClock.frame)
        val haze = YgannSkyDome.haze
        sea.safeGetUniform("Haze").set(haze.r, haze.g, haze.b)
        setRippleUniforms(sea, t)
        YgannTearDraw.setPoolUniforms(sea)
    }

    private fun useSeaShader(sea: ShaderInstance, layer: Float) {
        sea.safeGetUniform("Layer").set(layer)
        RenderSystem.setShader(seaShaderSupplier)
        bindSeaTexture()
    }

    private fun bindSeaTexture() {
        RenderSystem.setShaderTexture(0, SEA_TEX)
        // World-space UVs run far outside [0,1] so the source must tile; SimpleTexture defaults to
        // CLAMP, which would smear one edge texel across the whole sheet. Force REPEAT and LINEAR
        // (the latter tames moiré on the tiled noise toward the horizon). Cheap to set each frame
        // and survives the texture object being rebuilt on a resource reload.
        val seaTex = Minecraft.getInstance().textureManager.getTexture(SEA_TEX)
        RenderSystem.bindTexture(seaTex.id)
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL11.GL_REPEAT)
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL11.GL_REPEAT)
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR)
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR)
    }


    /** One ring's baked per-vertex data (pose-space position, alpha, uv), indexed by sector. */
    private class Ring {
        val x = FloatArray(SECTORS); val y = FloatArray(SECTORS); val z = FloatArray(SECTORS)
        val a = FloatArray(SECTORS)
        val u = FloatArray(SECTORS); val v = FloatArray(SECTORS)
    }

    private val ringA = Ring()
    private val ringB = Ring()

    private fun drawBackdrop(pose: Matrix4f, camX: Double, camZ: Double, domeR: Double) {
        val ts = Tesselator.getInstance()
        val bb = ts.builder
        bb.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR_TEX)
        val thr = cullCos * domeR
        var inner = ringA
        var outer = ringB
        fillBackdropRing(inner, 0, camX, camZ, domeR)
        for (ri in 0 until RINGS - 1) {
            fillBackdropRing(outer, ri + 1, camX, camZ, domeR)
            for (s in 0 until SECTORS) {
                val sNext = (s + 1) % SECTORS
                // Off-screen cull: skip rear sectors (behind the camera hides nothing visible).
                if (cullLkX * inner.x[s] + cullLkY * inner.y[s] + cullLkZ * inner.z[s] < thr &&
                    cullLkX * inner.x[sNext] + cullLkY * inner.y[sNext] + cullLkZ * inner.z[sNext] < thr &&
                    cullLkX * outer.x[sNext] + cullLkY * outer.y[sNext] + cullLkZ * outer.z[sNext] < thr &&
                    cullLkX * outer.x[s] + cullLkY * outer.y[s] + cullLkZ * outer.z[s] < thr
                ) continue
                emit(bb, pose, inner, s)
                emit(bb, pose, inner, sNext)
                emit(bb, pose, outer, sNext)
                emit(bb, pose, outer, s)
            }
            val tmp = inner; inner = outer; outer = tmp
        }
        ts.end()
    }

    // The far-swell shade and the fog tint are per fragment in the sea shader: the rings are ~80
    // blocks apart at the grid rim, too coarse to carry the 200-block swell without a seam.
    private fun fillBackdropRing(ring: Ring, ri: Int, camX: Double, camZ: Double, domeR: Double) {
        val r = ringR[ri]
        val alpha = ringAlpha[ri]
        val horizY = (-ringSinTheta[ri] * domeR).toFloat()
        val horizR = ringCosTheta[ri] * domeR
        for (s in 0 until SECTORS) {
            val sc = sectorCos[s]
            val ss = sectorSin[s]
            ring.x[s] = (horizR * sc).toFloat()
            ring.y[s] = horizY
            ring.z[s] = (horizR * ss).toFloat()
            ring.a[s] = alpha
            ring.u[s] = ((camX + r * sc) / TEX_SCALE).toFloat()
            ring.v[s] = ((camZ + r * ss) / TEX_SCALE).toFloat()
        }
    }

    private fun emit(bb: BufferBuilder, pose: Matrix4f, ring: Ring, s: Int) {
        bb.vertex(pose, ring.x[s], ring.y[s], ring.z[s])
            .color(1f, 1f, 1f, ring.a[s])
            .uv(ring.u[s], ring.v[s])
            .endVertex()
    }

    //
    // The dome's vertices sample the world at *camera-relative* offsets (`camX + r·dir`), so every
    // vertex holds a fixed direction from the eye — the surface has zero translational parallax and
    // feels glued to the camera (the texture only looked world-pinned because its UV image slides
    // over that fixed mesh). This grid instead pins its vertices to *fixed world positions*: as the
    // camera moves, each vertex's direction changes, so the whole surface — waves and all — flows
    // past you. The grid is snapped to its cell size so that when the camera crosses a cell the grid
    // shifts by exactly one cell, leaving the (world-sampled) image seamless. It projects to the
    // dome radius like the backdrop, so it never clips, and fades into the backdrop at its rim.

    /** World cell size of the foreground grid (blocks): ~3 points per wavelength of the 25-block
     *  finest octave. Smaller waves need a finer cell, which costs vertices. */
    private const val FG_CELL: Double = 9.0

    /** Half the grid span in cells. The grid covers ±`FG_HALF·FG_CELL` = ±576 blocks. Perf knob:
     *  up to (2·FG_HALF+1)² ≈ 16.6k vertices; only the ones near the view cone get waves. */
    private const val FG_HALF: Int = 64

    /** Blocks over which the grid edge feathers (alpha + wave-amplitude) into the flat backdrop. */
    private const val FG_FADE_WIDTH: Double = 48.0

    /** Interior opacity of the wave grid. Below 1 so the submerged eyes drawn behind it glimmer up
     *  through the dark water. The 1−this fraction reveals the flat backdrop (also dark sea) behind,
     *  so the sea still reads as solid. */
    private const val FG_OPACITY: Float = 0.8f

    /** Extra cone angle (radians) for the flat proxy. A vertex moves at most |h|/r off its flat
     *  direction, so inside [FLAT_EXACT_R] every vertex gets waves. */
    private const val FLAT_CULL_EXTRA: Double = 0.2
    private const val FLAT_EXACT_R: Double = SEA_HEIGHT_BOUND / FLAT_CULL_EXTRA

    /** tan(4°): nearer than depth / this, the far swell has its full relief. */
    private val RELIEF_FULL_TAN = Math.tan(Math.toRadians(4.0))

    private const val BACKDROP_LAYER: Float = 1f
    private const val GRID_LAYER: Float = 0f

    private val FG_VERTS = 2 * FG_HALF + 1
    private val FG_FADE_END = FG_HALF * FG_CELL              // inscribed-circle rim radius
    private val FG_FADE_START = FG_FADE_END - FG_FADE_WIDTH

    init {
        check(FG_FADE_END == SEA_GRID_RIM) { "the grid rim and the wave fade end must match" }
    }

    /** One grid row's baked per-vertex data, indexed by column. */
    private class GridRow(n: Int) {
        val x = FloatArray(n); val y = FloatArray(n); val z = FloatArray(n)
        val shade = FloatArray(n); val a = FloatArray(n)
        val u = FloatArray(n); val v = FloatArray(n)
        /** False when the waves were skipped: the vertex is far off screen and its height is not real. */
        val valid = BooleanArray(n)
    }

    private val fgRowA = GridRow(FG_VERTS)
    private val fgRowB = GridRow(FG_VERTS)
    private val fgFlatVisible = BooleanArray(FG_VERTS * FG_VERTS)
    private val eventSample = SeaEventSample()

    private fun drawForeground(pose: Matrix4f, camX: Double, camZ: Double, domeR: Double, t: Double) {
        val depth = seaDepth
        // Snap the grid origin to the cell lattice so the world-anchored vertices only ever shift by
        // whole cells as the camera moves — the seam-free condition.
        val anchorX = Math.floor(camX / FG_CELL) * FG_CELL
        val anchorZ = Math.floor(camZ / FG_CELL) * FG_CELL
        markFlatVisible(anchorX - camX, anchorZ - camZ, depth)

        val ts = Tesselator.getInstance()
        val bb = ts.builder
        bb.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR_TEX)

        val thr = cullCos * domeR
        var prev = fgRowA
        var cur = fgRowB
        fillGridRow(prev, 0, anchorX, anchorZ, camX, camZ, domeR, depth, t)
        for (j in 0 until FG_VERTS - 1) {
            fillGridRow(cur, j + 1, anchorX, anchorZ, camX, camZ, domeR, depth, t)
            for (i in 0 until FG_VERTS - 1) {
                if (!prev.valid[i] || !prev.valid[i + 1] || !cur.valid[i + 1] || !cur.valid[i]) continue
                // Skip quads entirely past the fade rim (all four corners fully transparent).
                if (prev.a[i] == 0f && prev.a[i + 1] == 0f && cur.a[i + 1] == 0f && cur.a[i] == 0f) continue
                // Off-screen cull: skip quads whose four (dome-projected) corners are all outside the
                // view cone — the ~half of the 360° grid behind the camera. Look-preserving.
                if (cullLkX * prev.x[i] + cullLkY * prev.y[i] + cullLkZ * prev.z[i] < thr &&
                    cullLkX * prev.x[i + 1] + cullLkY * prev.y[i + 1] + cullLkZ * prev.z[i + 1] < thr &&
                    cullLkX * cur.x[i + 1] + cullLkY * cur.y[i + 1] + cullLkZ * cur.z[i + 1] < thr &&
                    cullLkX * cur.x[i] + cullLkY * cur.y[i] + cullLkZ * cur.z[i] < thr
                ) continue
                emitGridVert(bb, pose, prev, i)
                emitGridVert(bb, pose, prev, i + 1)
                emitGridVert(bb, pose, cur, i + 1)
                emitGridVert(bb, pose, cur, i)
            }
            val tmp = prev; prev = cur; cur = tmp
        }
        ts.end()
    }

    /** Flags each vertex whose flat (h = 0) direction is in the widened cone; offsets are anchor − camera. */
    private fun markFlatVisible(offX: Double, offZ: Double, depth: Double) {
        for (j in 0 until FG_VERTS) {
            val ddz = offZ + (j - FG_HALF) * FG_CELL
            for (i in 0 until FG_VERTS) {
                val ddx = offX + (i - FG_HALF) * FG_CELL
                val r2 = ddx * ddx + ddz * ddz
                fgFlatVisible[j * FG_VERTS + i] = r2 < FLAT_EXACT_R * FLAT_EXACT_R ||
                    cullLkX * ddx - cullLkY * depth + cullLkZ * ddz >= flatCullCos * sqrt(r2 + depth * depth)
            }
        }
    }

    /** A vertex needs real waves if any quad it touches has a flat-visible corner. */
    private fun needsWaves(i: Int, j: Int): Boolean {
        for (jj in maxOf(0, j - 1)..minOf(FG_VERTS - 1, j + 1)) {
            for (ii in maxOf(0, i - 1)..minOf(FG_VERTS - 1, i + 1)) {
                if (fgFlatVisible[jj * FG_VERTS + ii]) return true
            }
        }
        return false
    }

    private fun fillGridRow(
        row: GridRow, j: Int, anchorX: Double, anchorZ: Double,
        camX: Double, camZ: Double, domeR: Double, depth: Double, t: Double,
    ) {
        val gz = anchorZ + (j - FG_HALF) * FG_CELL
        for (i in 0 until FG_VERTS) {
            val gx = anchorX + (i - FG_HALF) * FG_CELL
            val ddx = gx - camX
            val ddz = gz - camZ
            val rH = sqrt(ddx * ddx + ddz * ddz)
            // Rim feather: tapers the height to flat and the alpha to zero into the flat backdrop.
            val fade = (1.0 - smoothstep(FG_FADE_START, FG_FADE_END, rH))
            val valid = seaWaveFade(rH) == 0.0 || needsWaves(i, j)
            row.valid[i] = valid
            // A quad with an invalid corner is skipped, so nothing reads this vertex: no sea sample for it.
            if (!valid) continue
            val h = seaSurfaceAt(gx, gz, rH, depth, t)
            val dy = h * fade - depth
            val scale = domeR / sqrt(ddx * ddx + dy * dy + ddz * ddz)
            row.x[i] = (ddx * scale).toFloat()
            row.y[i] = (dy * scale).toFloat()
            row.z[i] = (ddz * scale).toFloat()
            row.shade[i] = seaShade(h).toFloat()
            row.a[i] = (fade * FG_OPACITY).toFloat()
            row.u[i] = (gx / TEX_SCALE).toFloat()
            row.v[i] = (gz / TEX_SCALE).toFloat()
        }
    }

    /**
     * Grid height (blocks) at world ([gx], [gz]), [rH] from the camera, with the running sea event.
     * The tentacles ride this too, so a base does not slide against the waves.
     */
    internal fun seaSurfaceAt(gx: Double, gz: Double, rH: Double, depth: Double, t: Double): Double {
        YgannSeaEventClock.frame.sample(gx, gz, eventSample)
        val sx = gx + eventSample.warpX
        val sz = gz + eventSample.warpZ
        val region = seaSwellRegion(sx, sz, t)
        val relief = if (rH <= depth / RELIEF_FULL_TAN) 1.0 else seaHorizonRelief(Math.toDegrees(atan2(depth, rH)))
        val waveFade = seaWaveFade(rH)
        val own = if (waveFade > 0.0) {
            seaOwnWaves(sx, sz, t, seaDetail(rH), region, flowWander) * eventSample.hMul
        } else {
            0.0
        }
        val far = (seaFarSwell(sx, sz, region) * eventSample.hMul + eventSample.hAdd) * relief
        return seaGridHeight(far, own, waveFade)
    }

    private fun emitGridVert(bb: BufferBuilder, pose: Matrix4f, row: GridRow, i: Int) {
        val shade = row.shade[i]
        bb.vertex(pose, row.x[i], row.y[i], row.z[i])
            .color(shade, shade, shade, row.a[i])
            .uv(row.u[i], row.v[i])
            .endVertex()
    }


    /** Half-texel inset (texture is 64 px tall) so a quad's frame band samples strictly inside
     *  its own 16-px frame under NEAREST filtering, never the neighbour's edge row. */
    private const val EYE_V_INSET: Float = 0.5f / 64f

    /** Reusable scratch for [projectSubmergedEye] — one render thread, read immediately. */
    private val projScratch = DoubleArray(3)

    /**
     * Project a world point onto the **submerged** eye plane — a flat sheet [EYE_SUBMERGE] blocks
     * below the sea-level, beneath the waves. No wave displacement (the eye lies under them), so the
     * eye renders flat and a touch toward the nadir relative to the surface above it; the wave grid
     * drawn in front (translucent) is what makes it read as glimpsed below the water. Result written
     * to [projScratch].
     */
    private fun projectSubmergedEye(wx: Double, wz: Double, camX: Double, camZ: Double, domeR: Double) {
        projectOffset(wx - camX, -(seaDepth + EYE_SUBMERGE), wz - camZ, domeR)
    }

    /** Camera offset (sea-depth frame) to the dome, in [projScratch]. Direction only, so no far plane cuts it. */
    private fun projectOffset(ddx: Double, dy: Double, ddz: Double, domeR: Double) {
        val scale = domeR / sqrt(ddx * ddx + dy * dy + ddz * ddz)
        projScratch[0] = ddx * scale
        projScratch[1] = dy * scale
        projScratch[2] = ddz * scale
    }

    @Suppress("LongParameterList") // Scalars, so the per-frame call does not allocate.
    private fun drawTears(pose: Matrix4f, camX: Double, trueCamY: Double, camZ: Double, skyCamY: Double, domeR: Double, over: Boolean) {
        YgannTearDraw.drawSky(pose, camX, skyCamY, camZ, trueCamY, domeR, over, FG_OPACITY, FG_FADE_START, FG_FADE_END)
        // The tear shader blend is additive; the next core shader must not inherit it (see VolumeComposite.restore).
        OPAQUE_BLEND.apply()
        RenderSystem.enableBlend()
        RenderSystem.blendFunc(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA)
    }

    private fun drawEyes(pose: Matrix4f, camX: Double, camZ: Double, domeR: Double, t: Double) {
        RenderSystem.setShaderTexture(0, EYE_TEX)
        val ts = Tesselator.getInstance()
        val bb = ts.builder
        bb.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR_TEX)
        val now = Util.getMillis()
        val cx0 = Math.floor((camX - EYE_FIELD_R) / EYE_SPACING).toInt()
        val cx1 = Math.floor((camX + EYE_FIELD_R) / EYE_SPACING).toInt()
        val cz0 = Math.floor((camZ - EYE_FIELD_R) / EYE_SPACING).toInt()
        val cz1 = Math.floor((camZ + EYE_FIELD_R) / EYE_SPACING).toInt()
        for (cz in cz0..cz1) {
            for (cx in cx0..cx1) emitEye(bb, pose, cx, cz, camX, camZ, domeR, t, now, 0.0)
        }
        ts.end()
    }

    /** A crying eye shows through its cue even where the drifting density hides it now. */
    private fun drawCueEyes(pose: Matrix4f, camX: Double, camZ: Double, domeR: Double, t: Double) {
        RenderSystem.setShaderTexture(0, EYE_TEX)
        val ts = Tesselator.getInstance()
        val bb = ts.builder
        bb.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR_TEX)
        val now = Util.getMillis()
        for (k in 0 until YgannTearClient.viewCount) {
            val v = YgannTearClient.views[k]
            val life = v.s.life
            if (life >= 0.3) continue
            val cue = smoothstep(0.0, 0.05, life) * (1.0 - smoothstep(0.12, 0.3, life))
            if (cue > 0.0) emitEye(bb, pose, v.cellX, v.cellZ, camX, camZ, domeR, t, now, cue)
        }
        ts.end()
    }

    /**
     * One eye of the lattice. [cue] 0 draws it at its density presence; above 0 draws only the part of the
     * cue that the presence does not already show, so field + cue = max(presence, cue).
     */
    @Suppress("LongParameterList") // Scalars, so the per-cell loop does not allocate.
    private fun emitEye(
        bb: BufferBuilder, pose: Matrix4f, cx: Int, cz: Int, camX: Double, camZ: Double, domeR: Double,
        t: Double, now: Long, cue: Double,
    ) {
        val ex = cx * EYE_SPACING + (seaHash01(cx, cz, 1) - 0.5) * EYE_SPACING * EYE_JITTER
        val ez = cz * EYE_SPACING + (seaHash01(cx, cz, 2) - 0.5) * EYE_SPACING * EYE_JITTER
        // Drifting value-noise density: the clumps and voids migrate, and eyes wink in and out at the threshold.
        val cellRand = seaHash01(cx, cz, 0)
        val presence = smoothstep(cellRand, cellRand + EYE_PRESENCE_BAND, seaEyeDensity(ex, ez, t))
        val shown = if (cue > 0.0) cue - presence else presence
        if (shown <= 0.0) return
        val ddx = ex - camX
        val ddz = ez - camZ
        val d2 = ddx * ddx + ddz * ddz
        if (d2 > EYE_FIELD_R * EYE_FIELD_R) return
        val dist = sqrt(d2)
        // The grid dims the eyes under it; dividing by the transmitted share makes near and far eyes match.
        val targetVisible = EYE_MAX_ALPHA * (1f - FG_OPACITY)
        val gridOver = FG_OPACITY * (1.0 - smoothstep(FG_FADE_START, FG_FADE_END, dist)).toFloat()
        val edgeFade = (1.0 - smoothstep(EYE_FIELD_R - EYE_FIELD_FADE, EYE_FIELD_R, dist)).toFloat()
        val perEye = 0.5f + seaHash01(cx, cz, 5).toFloat() * 0.5f
        val alpha = (targetVisible / (1f - gridOver) * edgeFade * perEye * shown.toFloat()).coerceAtMost(1f)
        if (alpha <= 0.01f) return
        // Blink rate from a smooth noise field (coherent fast and slow regions); a random phase per eye.
        val rateNoise = seaValueNoise(ex / EYE_RATE_NOISE_SCALE, ez / EYE_RATE_NOISE_SCALE, 11)
        val frameDurMs = EYE_FRAME_MS * (EYE_RATE_FAST + rateNoise * (EYE_RATE_SLOW - EYE_RATE_FAST))
        val phaseFrames = (seaHash01(cx, cz, 4) * EYE_FRAMES).toInt()
        val frame = (((now / frameDurMs).toLong() + phaseFrames) % EYE_FRAMES).toInt()
        val v0 = frame.toFloat() / EYE_FRAMES + EYE_V_INSET
        val v1 = (frame + 1).toFloat() / EYE_FRAMES - EYE_V_INSET
        val ang = seaHash01(cx, cz, 6) * (2.0 * Math.PI)
        val sz = EYE_SIZE * 0.5 * (0.75 + seaHash01(cx, cz, 8) * 0.6)
        val ax = cos(ang) * sz
        val az = sin(ang) * sz
        val bx = -az
        val bz = ax
        emitDecalCorner(bb, pose, ex - ax - bx, ez - az - bz, camX, camZ, domeR, 0f, v1, alpha)
        emitDecalCorner(bb, pose, ex + ax - bx, ez + az - bz, camX, camZ, domeR, 1f, v1, alpha)
        emitDecalCorner(bb, pose, ex + ax + bx, ez + az + bz, camX, camZ, domeR, 1f, v0, alpha)
        emitDecalCorner(bb, pose, ex - ax + bx, ez - az + bz, camX, camZ, domeR, 0f, v0, alpha)
    }


    private fun emitDecalCorner(
        bb: BufferBuilder, pose: Matrix4f,
        wx: Double, wz: Double, camX: Double, camZ: Double, domeR: Double,
        u: Float, v: Float, alpha: Float,
    ) {
        projectSubmergedEye(wx, wz, camX, camZ, domeR)
        bb.vertex(pose, projScratch[0].toFloat(), projScratch[1].toFloat(), projScratch[2].toFloat())
            .color(1f, 1f, 1f, alpha)
            .uv(u, v)
            .endVertex()
    }
}

internal fun ShaderInstance.setSeaEventUniforms(ev: SeaEventFrame) {
    safeGetUniform("EventKind").set(ev.event?.shaderId ?: 0f)
    safeGetUniform("EventPhase").set(ev.phase.toFloat())
    safeGetUniform("EventTime").set(ev.elapsed.toFloat())
    safeGetUniform("EventOrigin").set(ev.originX.toFloat(), ev.originZ.toFloat())
    safeGetUniform("EventAxis").set(ev.axisX.toFloat(), ev.axisZ.toFloat())
    setTendrilUniforms(ev)
}
