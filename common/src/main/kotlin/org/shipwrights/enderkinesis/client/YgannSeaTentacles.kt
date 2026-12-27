package org.shipwrights.enderkinesis.client

import com.mojang.blaze3d.platform.GlStateManager
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.blaze3d.vertex.BufferBuilder
import com.mojang.blaze3d.vertex.BufferUploader
import com.mojang.blaze3d.vertex.DefaultVertexFormat
import com.mojang.blaze3d.vertex.Tesselator
import com.mojang.blaze3d.vertex.VertexBuffer
import com.mojang.blaze3d.vertex.VertexFormat
import dev.architectury.event.events.client.ClientReloadShadersEvent
import net.minecraft.Util
import net.minecraft.client.Minecraft
import net.minecraft.client.animation.KeyframeAnimations
import net.minecraft.client.renderer.ShaderInstance
import net.minecraft.resources.ResourceLocation
import org.joml.Matrix4f
import org.joml.Vector3f
import org.lwjgl.opengl.GL11
import org.lwjgl.opengl.GL12
import org.shipwrights.enderkinesis.EnderkinesisMod
import org.shipwrights.enderkinesis.client.model.TentacleAnimation
import org.shipwrights.enderkinesis.client.model.TentacleModel
import org.shipwrights.enderkinesis.util.smoothstep
import java.util.function.Supplier
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Per-frame view of the sky pass, filled by [YgannAbyssWrithingSea]. Render thread only. */
internal class SeaView {
    var camX = 0.0
    var camZ = 0.0
    var depth = 0.0
    var domeR = 0.0
    var t = 0.0
    var wander = 0.0
    var lookX = 0.0
    var lookY = 0.0
    var lookZ = 0.0
    var cullCos = -1.0
    var renderDistance = 0
}

/**
 * The tentacle field of the writhing sea, dome-projected in the sky pass like the sea. The six boxes of
 * [TentacleModel] are emitted here, so each box can take its own length and thickness. Render thread only.
 */
object YgannSeaTentacles {

    private val TENT_TEX: ResourceLocation = EnderkinesisMod.id("textures/environment/ygann_abyss/writhing_tentacle.png")
    private val TENT_EMISSIVE_TEX: ResourceLocation =
        EnderkinesisMod.id("textures/environment/ygann_abyss/writhing_tentacle_emissive.png")

    private const val TENT_FADE = 0.15
    /** The shader discard level: a fade-in starts at the first alpha that can show. */
    private const val MIN_ALPHA = 0.004
    private const val MAX_FADE_DT = 0.1
    private const val FADE_RESET_GAP = 1.0
    private const val TENT_NEAR_SCALE = 6.0
    private const val TENT_MODEL_HEIGHT = 5.6
    /** Far tips reach this far toward eye level, so they tower over the horizon. */
    private const val TENT_HORIZON_FRAC = 1.9
    private const val TENT_FAR_SCALE_MAX = 105.0
    private const val TENT_DARK_NEAR_R = 400.0
    private const val TENT_DARK_FAR_R = 1100.0
    // Rate is frozen at birth: the phase is wall clock × rate, so a live rate would lurch as the player moves.
    private const val TENT_RATE_NEAR = 0.5
    private const val TENT_RATE_FAR = 0.1
    private const val TENT_RATE_FAR_R = 600.0
    private const val TENT_AMBIENT = 0.35f
    private const val TENT_LIGHT_X = 0.645f
    private const val TENT_LIGHT_Y = 0.484f
    private const val TENT_LIGHT_Z = 0.591f
    /** Black silhouettes past here re-pose only every [FAR_POSE_EVERY] frames. */
    private const val FAR_POSE_R = 1100.0
    private const val FAR_POSE_EVERY = 3
    /** UV2 cap for the water height; far tentacles send it, which turns the collar off. */
    private const val ABOVE_CAP = 60.0
    private const val ABOVE_OFFSET = 64.0
    private const val ABOVE_STEPS = 256.0
    private const val HAZE_STEPS = 10000.0
    // A tentacle scales as one rigid body toward the dome: s = domeR / (base distance + this), so its faces keep
    // their depth order and the depth across tentacles follows the true distance. Must exceed the reach below.
    internal const val DEPTH_SQUEEZE = 1200.0
    /** Upper bound of base-to-vertex distance, in model heights × scale: length 1.2 plus the 1.5-unit ground drop. */
    private const val REACH_PER_HEIGHT = 1.6

    /** Ripple births go relative to a base on this step, so the float uniform keeps fine steps. */
    private const val RIPPLE_BASE_STEP = 64.0
    // Velocity of the waterline crossing over at least this span; a millisecond clock is too coarse per frame.
    private const val VELOCITY_MIN_DT = 0.05
    private const val VELOCITY_MAX_DT = 0.25

    private const val CAP = 4096
    private const val JOINTS = 6
    private const val ANGLES = JOINTS * 3

    private var shader: ShaderInstance? = null
    private var glowShader: ShaderInstance? = null
    private val shaderSupplier: Supplier<ShaderInstance> = Supplier { checkNotNull(shader) }
    private val glowSupplier: Supplier<ShaderInstance> = Supplier { checkNotNull(glowShader) }

    private var model: TentacleModel? = null
    private val tentVec = Vector3f()
    private val glowBuf = BufferBuilder(2097152)
    private val fadeBuf = BufferBuilder(262144)
    private val fadeGlowBuf = BufferBuilder(65536)

    // Two cell lists, swapped on rebuild, so the frozen rate and pose carry over without allocation.
    private class CellList {
        val cellX = IntArray(CAP)
        val cellZ = IntArray(CAP)
        val rate = DoubleArray(CAP)
        val angles = FloatArray(CAP * ANGLES)
        val posed = BooleanArray(CAP)
        val crossX = DoubleArray(CAP)
        val crossZ = DoubleArray(CAP)
        val crossT = DoubleArray(CAP)
        val velX = DoubleArray(CAP)
        val velZ = DoubleArray(CAP)
        val ramp = DoubleArray(CAP)
        var count = 0
    }

    private var cells = CellList()
    private var spare = CellList()
    private var cacheKey = Long.MIN_VALUE
    private val rendered = BooleanArray(CAP)
    private var frameIndex = 0

    /** Stamps and push bases from this frame, sent to the sea shader on the next one. */
    internal val ripples = RippleSlots()
    internal val pushes = PushSlots()
    private val src = TentSource()
    private val chainPt = Vector3f()
    private var lastFrameT = Double.NaN
    private var frameDt = 0.0

    // The tentacle being emitted; set in drawCell, read in emitBox.
    private var drawTint = 1f
    private var drawAlpha = 1f
    private var drawGlowAlpha = 1f
    private var drawLen = 1f
    private var drawThick = 1f
    private var drawWaterY = 0.0
    private var drawCollar = false
    private var drawHaze = 0
    private var drawScale = 1f
    private var depthVbo: VertexBuffer? = null
    private var fadeVbo: VertexBuffer? = null

    private val place = Matrix4f()
    private val joint = Matrix4f()
    private val full = Matrix4f()
    private val pos = Vector3f()
    private val nrm = Vector3f()

    fun init() {
        ClientReloadShadersEvent.EVENT.register { provider, sink ->
            val res = namespacedShaderProvider(provider, EnderkinesisMod.MOD_ID)
            sink.registerShader(
                ShaderInstance(res, "rendertype_ygann_tentacle", DefaultVertexFormat.POSITION_COLOR_TEX_LIGHTMAP),
            ) { shader = it }
            sink.registerShader(
                ShaderInstance(res, "rendertype_ygann_tentacle_glow", DefaultVertexFormat.POSITION_COLOR_TEX_LIGHTMAP),
            ) { glowShader = it }
        }
    }

    private fun model(): TentacleModel =
        model ?: TentacleModel(TentacleModel.createMesh().bakeRoot()).also { model = it }

    private fun refreshCells(view: SeaView) {
        val ccx = tentCamCell(view.camX)
        val ccz = tentCamCell(view.camZ)
        val key = tentCacheKey(ccx, ccz, view.renderDistance)
        if (key == cacheKey) return
        val next = spare
        next.count = collectTentCells(ccx, ccz, next.cellX, next.cellZ)
        // Both lists are in (z, x) scan order, so one merge pass carries the state over.
        val cur = cells
        var j = 0
        for (i in 0 until next.count) {
            val z = next.cellZ[i]
            val x = next.cellX[i]
            while (j < cur.count && (cur.cellZ[j] < z || (cur.cellZ[j] == z && cur.cellX[j] < x))) j++
            if (j < cur.count && cur.cellZ[j] == z && cur.cellX[j] == x) {
                next.rate[i] = cur.rate[j]
                next.posed[i] = cur.posed[j]
                System.arraycopy(cur.angles, j * ANGLES, next.angles, i * ANGLES, ANGLES)
                next.crossX[i] = cur.crossX[j]
                next.crossZ[i] = cur.crossZ[j]
                next.crossT[i] = cur.crossT[j]
                next.velX[i] = cur.velX[j]
                next.velZ[i] = cur.velZ[j]
                next.ramp[i] = cur.ramp[j]
            } else {
                next.rate[i] = Double.NaN
                next.posed[i] = false
                next.crossT[i] = Double.NaN
                next.velX[i] = Double.NaN
                next.ramp[i] = 0.0
            }
        }
        spare = cur
        cells = next
        cacheKey = key
    }

    internal fun render(pose: Matrix4f, view: SeaView) {
        val dt = if (lastFrameT.isNaN()) 0.0 else view.t - lastFrameT
        lastFrameT = view.t
        ripples.begin(view.t, Math.floor(view.t / RIPPLE_BASE_STEP) * RIPPLE_BASE_STEP)
        pushes.begin()
        if (shader == null || glowShader == null) {
            ripples.commit()
            pushes.commit(dt)
            return
        }
        refreshCells(view)
        frameIndex++
        // After a gap (dimension entry, paused render) the field fades in again instead of showing at once.
        if (dt > FADE_RESET_GAP) cells.ramp.fill(0.0, 0, cells.count)
        frameDt = dt.coerceIn(0.0, MAX_FADE_DT)
        val ts = Tesselator.getInstance()
        val bb = ts.builder
        bb.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR_TEX_LIGHTMAP)
        glowBuf.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR_TEX_LIGHTMAP)
        fadeBuf.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR_TEX_LIGHTMAP)
        fadeGlowBuf.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR_TEX_LIGHTMAP)
        val list = cells
        for (k in 0 until list.count) {
            rendered[k] = false
            drawCell(list, k, pose, view, bb)
        }
        // A tentacle that did not render this frame is reborn later with a fresh birth rate.
        for (k in 0 until list.count) if (!rendered[k]) list.rate[k] = Double.NaN
        ripples.commit()
        pushes.commit(dt)

        val body = checkNotNull(shader)
        val glow = checkNotNull(glowShader)
        val haze = YgannSkyDome.haze
        body.safeGetUniform("Haze").set(haze.r, haze.g, haze.b)
        glow.safeGetUniform("Haze").set(haze.r, haze.g, haze.b)
        RenderSystem.enableCull()
        RenderSystem.enableDepthTest()
        RenderSystem.depthFunc(GL11.GL_LEQUAL)
        // Fading tentacles go after the solid set, so their prepass depth cannot cut a hole in a solid one behind them.
        drawSet(bb, glowBuf, body, solid = true)
        drawSet(fadeBuf, fadeGlowBuf, body, solid = false)
        RenderSystem.defaultBlendFunc()
        RenderSystem.depthMask(false)
        RenderSystem.disableDepthTest()
    }

    /** The tentacle depth stays for the sky-pass tears; this ends it, as nothing before the sky writes depth in a frame. */
    internal fun clearSkyDepth() {
        RenderSystem.depthMask(true)
        RenderSystem.clearDepth(1.0)
        RenderSystem.clear(GL11.GL_DEPTH_BUFFER_BIT, Minecraft.ON_OSX)
        RenderSystem.depthMask(false)
    }

    private fun drawSet(bodyBuf: BufferBuilder, glowOut: BufferBuilder, body: ShaderInstance, solid: Boolean) {
        RenderSystem.setShader(shaderSupplier)
        bindTentacleTexture(TENT_TEX)
        val vbo = if (solid) {
            depthVbo ?: VertexBuffer(VertexBuffer.Usage.DYNAMIC).also { depthVbo = it }
        } else {
            fadeVbo ?: VertexBuffer(VertexBuffer.Usage.DYNAMIC).also { fadeVbo = it }
        }
        // Vanilla BlendMode.apply() skips a mode equal to lastApplied, and the glow apply does not update lastApplied,
        // so without these the body after a glow draw kept the additive func and drew pale.
        RenderSystem.enableBlend()
        RenderSystem.blendFunc(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA)
        drawBodyWithDepthPrepass(bodyBuf.end(), body, vbo)
        RenderSystem.setShader(glowSupplier)
        bindTentacleTexture(TENT_EMISSIVE_TEX)
        RenderSystem.blendFunc(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE)
        BufferUploader.drawWithShader(glowOut.end())
    }

    // Depth first, then colour on the nearest face only, so a fading tentacle reads as one silhouette.
    private fun drawBodyWithDepthPrepass(rendered: BufferBuilder.RenderedBuffer, body: ShaderInstance, vbo: VertexBuffer) {
        if (rendered.isEmpty) {
            rendered.release()
            RenderSystem.depthMask(false)
            return
        }
        vbo.bind()
        vbo.upload(rendered)
        val modelView = RenderSystem.getModelViewMatrix()
        val projection = RenderSystem.getProjectionMatrix()
        RenderSystem.colorMask(false, false, false, false)
        RenderSystem.depthMask(true)
        vbo.drawWithShader(modelView, projection, body)
        RenderSystem.colorMask(true, true, true, true)
        RenderSystem.depthMask(false)
        vbo.drawWithShader(modelView, projection, body)
        VertexBuffer.unbind()
        BufferUploader.invalidate()
    }

    @Suppress("LongMethod") // One tentacle's gate, placement and emit; split only by passing a dozen locals.
    private fun drawCell(list: CellList, k: Int, pose: Matrix4f, view: SeaView, bb: BufferBuilder) {
        val cx = list.cellX[k]
        val cz = list.cellZ[k]
        val x = cx * TENT_SPACING + (seaHash01(cx, cz, 21) - 0.5) * TENT_SPACING * TENT_JITTER
        val z = cz * TENT_SPACING + (seaHash01(cx, cz, 22) - 0.5) * TENT_SPACING * TENT_JITTER
        val ddx = x - view.camX
        val ddz = z - view.camZ
        val dist = sqrt(ddx * ddx + ddz * ddz)
        // A tentacle that leaves the gate or its life keeps its true pose and fades out, so it never blinks off.
        val gated = dist <= TENT_FIELD_R && tentPassesGate(seaHash01(cx, cz, 28), dist)
        if (!gated && list.ramp[k] <= 0.0) return
        val cellRand = seaHash01(cx, cz, 27)
        val life = tentLife(x, z, cellRand, view.t).coerceAtLeast(0.0)
        val sizeT = tentSizeT(dist)
        val target = if (gated) {
            smoothstep(0.0, TENT_FADE, life) * (1.0 - smoothstep(TENT_FIELD_R - TENT_FIELD_FADE, TENT_FIELD_R, dist))
        } else {
            0.0
        }
        list.ramp[k] = tentFadeRamp(list.ramp[k], target, frameDt, tentFadeWindow(sizeT))
        val alpha = tentFadeEase(list.ramp[k])
        if (alpha <= MIN_ALPHA) return
        rendered[k] = true
        if (list.rate[k].isNaN()) {
            list.rate[k] = (TENT_RATE_NEAR + (TENT_RATE_FAR - TENT_RATE_NEAR) * (dist / TENT_RATE_FAR_R).coerceIn(0.0, 1.0)) *
                (0.85 + seaHash01(cx, cz, 25) * 0.3)
        }
        val hash = seaHash01(cx, cz, 29)
        val sizeVar = 0.85 + seaHash01(cx, cz, 24) * 0.3
        src.cellX = cx
        src.cellZ = cz
        src.x = x
        src.z = z
        src.dist = dist
        src.cellRand = cellRand
        src.hash = hash
        src.sizeVar = sizeVar
        ripples.offerRise(view, src)

        val depth = view.depth
        val farScale = ((depth + SEA_EYE_SUBMERGE) * TENT_HORIZON_FRAC / TENT_MODEL_HEIGHT).coerceAtMost(TENT_FAR_SCALE_MAX)
        val scale = (TENT_NEAR_SCALE + (farScale - TENT_NEAR_SCALE) * sizeT) * sizeVar
        val sink = (1.0 - life) * TENT_SINK * TENT_CURL_SINK
        val waterY = if (dist < TENT_RIDE_R) YgannAbyssWrithingSea.seaSurfaceAt(x, z, dist, depth, view.t) else 0.0
        val baseY = -(depth + tentBaseDepth(sizeT)) - sink + waterY

        val tipY = baseY + TENT_MODEL_HEIGHT * scale
        val dotBase = (view.lookX * ddx + view.lookY * baseY + view.lookZ * ddz) / sqrt(ddx * ddx + baseY * baseY + ddz * ddz)
        val dotTip = (view.lookX * ddx + view.lookY * tipY + view.lookZ * ddz) / sqrt(ddx * ddx + tipY * tipY + ddz * ddz)
        if (maxOf(dotBase, dotTip) < view.cullCos) return

        val o = k * ANGLES
        if (!list.posed[k] || dist <= FAR_POSE_R || (frameIndex + k) % FAR_POSE_EVERY == 0) {
            poseInto(list, k, cx, cz, hash, life)
        }
        place.identity().translate(ddx.toFloat(), baseY.toFloat(), ddz.toFloat())
        if (dist < TENT_RIDE_R) {
            val flow = seaFlowAngle(x, z, view.wander)
            // Lean down-current: turn about the horizontal axis at right angles to the flow.
            place.rotate(TENT_LEAN.toFloat(), (-sin(flow)).toFloat(), 0f, cos(flow).toFloat())
        }
        place.rotateY((seaHash01(cx, cz, 23) * 2.0 * Math.PI).toFloat())
            .scale(scale.toFloat())
            // Mojang entity framing: flip Y-down to up, then drop the 24-px Blockbench ground.
            .scale(-1f, -1f, 1f)
            .translate(0f, -1.501f, 0f)

        drawTint = (1.0 - smoothstep(TENT_DARK_NEAR_R, TENT_DARK_FAR_R, dist)).toFloat()
        drawAlpha = alpha.toFloat()
        // The additive tip reads far brighter than the dark body at low alpha, so it comes in after the body.
        drawGlowAlpha = (alpha * alpha).toFloat()
        val solid = list.ramp[k] >= 1.0
        val bodyOut = if (solid) bb else fadeBuf
        val glowOut = if (solid) glowBuf else fadeGlowBuf
        drawHaze = (tentHaze(dist) * HAZE_STEPS).toInt()
        val reach = TENT_MODEL_HEIGHT * scale * REACH_PER_HEIGHT
        drawScale = (view.domeR / (sqrt(ddx * ddx + baseY * baseY + ddz * ddz) + maxOf(DEPTH_SQUEEZE, reach))).toFloat()
        drawCollar = dist < TENT_RIDE_R
        drawWaterY = waterY
        drawLen = tentLengthMul(hash).toFloat()
        drawThick = tentThickMul(hash).toFloat()
        joint.identity()
        for (i in 0 until JOINTS) {
            val box = TentacleModel.BOXES[i]
            joint.translate(0f, (if (i == 0) box[0] else box[0] * drawLen) / 16f, 0f)
                .rotateZYX(list.angles[o + i * 3 + 2], list.angles[o + i * 3 + 1], list.angles[o + i * 3])
            full.set(place).mul(joint)
            emitBox(bodyOut, pose, view, box, shaded = true)
            if (i == JOINTS - 1) emitBox(glowOut, pose, view, box, shaded = false)
        }
        if (dist <= RIPPLE_RANGE) reactToWater(list, k, view, scale)
    }

    /** Options 13 and 14: where the posed chain (joints + tip end) crosses the water, and how fast that point moves. */
    private fun reactToWater(list: CellList, k: Int, view: SeaView, scale: Double) {
        val o = k * ANGLES
        val waterY = (drawWaterY - view.depth).toFloat()
        var seg = -1
        var hitX = 0f
        var hitZ = 0f
        var prevX = 0f
        var prevY = 0f
        var prevZ = 0f
        joint.identity()
        for (i in 0..JOINTS) {
            if (i < JOINTS) {
                val box = TentacleModel.BOXES[i]
                joint.translate(0f, (if (i == 0) box[0] else box[0] * drawLen) / 16f, 0f)
                    .rotateZYX(list.angles[o + i * 3 + 2], list.angles[o + i * 3 + 1], list.angles[o + i * 3])
                full.set(place).mul(joint).transformPosition(chainPt.set(0f, 0f, 0f))
            } else {
                full.transformPosition(chainPt.set(0f, TentacleModel.BOXES[JOINTS - 1][2] * drawLen / 16f, 0f))
            }
            if (i > 0 && prevY <= waterY && chainPt.y > waterY) {
                val f = (waterY - prevY) / (chainPt.y - prevY)
                hitX = prevX + (chainPt.x - prevX) * f
                hitZ = prevZ + (chainPt.z - prevZ) * f
                seg = i - 1
                break
            }
            prevX = chainPt.x
            prevY = chainPt.y
            prevZ = chainPt.z
        }
        if (seg < 0) {
            list.crossT[k] = Double.NaN
            return
        }
        val wx = hitX + view.camX
        val wz = hitZ + view.camZ
        val dt = view.t - list.crossT[k]
        if (!(dt <= VELOCITY_MAX_DT)) {
            list.crossX[k] = wx
            list.crossZ[k] = wz
            list.crossT[k] = view.t
            list.velX[k] = Double.NaN
            return
        }
        if (dt >= VELOCITY_MIN_DT) {
            list.velX[k] = (wx - list.crossX[k]) / dt
            list.velZ[k] = (wz - list.crossZ[k]) / dt
            list.crossX[k] = wx
            list.crossZ[k] = wz
            list.crossT[k] = view.t
        }
        val vx = list.velX[k]
        if (vx.isNaN()) return
        val vz = list.velZ[k]
        ripples.offerMotion(view, src, wx, wz, vx, vz)
        val radius = maxOf(PUSH_MIN_R, TentacleModel.BOXES[seg][4] / 2.0 * drawThick * scale / 16.0)
        pushes.offerBase(view, src, wx, wz, vx, vz, radius)
    }

    /** Keyframe pose + rest curve + curl, stored per cell so far tentacles can reuse it. */
    private fun poseInto(list: CellList, k: Int, cx: Int, cz: Int, hash: Double, life: Double) {
        val m = model()
        m.resetPose()
        // Wrapped to the loop length: vanilla turns this into a Float before its own modulo.
        val animMs = ((Util.getMillis() * list.rate[k]).toLong() + (seaHash01(cx, cz, 26) * TentacleAnimation.LENGTH_MS).toLong()) %
            TentacleAnimation.LENGTH_MS
        KeyframeAnimations.animate(m, TentacleAnimation.IDLE_WAVE, animMs, 1f, tentVec)
        val rest = tentRestType(hash)
        val o = k * ANGLES
        for (i in 0 until JOINTS) {
            val part = m.chain[i]
            val extra = if (i == 0) 0.0 else Math.toRadians(tentRestDeg(rest, i)) + tentCurlRad(life, i)
            list.angles[o + i * 3] = (part.xRot + extra).toFloat()
            list.angles[o + i * 3 + 1] = part.yRot
            list.angles[o + i * 3 + 2] = part.zRot
        }
        list.posed[k] = true
    }

    // 1.20.1 ModelPart.Cube faces: corner order, UV rect as indexes into U/V, local normal.
    private val FACE_CORNERS = arrayOf(
        intArrayOf(5, 4, 0, 1), intArrayOf(2, 3, 7, 6), intArrayOf(0, 4, 7, 3),
        intArrayOf(1, 0, 3, 2), intArrayOf(5, 1, 2, 6), intArrayOf(4, 5, 6, 7),
    )
    private val FACE_UV = arrayOf(
        intArrayOf(1, 0, 2, 1), intArrayOf(2, 1, 3, 0), intArrayOf(0, 1, 1, 2),
        intArrayOf(1, 1, 2, 2), intArrayOf(2, 1, 4, 2), intArrayOf(4, 1, 5, 2),
    )
    private val FACE_NORMAL = arrayOf(
        floatArrayOf(0f, -1f, 0f), floatArrayOf(0f, 1f, 0f), floatArrayOf(-1f, 0f, 0f),
        floatArrayOf(0f, 0f, -1f), floatArrayOf(1f, 0f, 0f), floatArrayOf(0f, 0f, 1f),
    )
    private val CORNER = arrayOf(
        intArrayOf(0, 0, 0), intArrayOf(1, 0, 0), intArrayOf(1, 1, 0), intArrayOf(0, 1, 0),
        intArrayOf(0, 0, 1), intArrayOf(1, 0, 1), intArrayOf(1, 1, 1), intArrayOf(0, 1, 1),
    )
    // Corner k of a face takes (u2,v1), (u1,v1), (u1,v2), (u2,v2).
    private val CORNER_U2 = booleanArrayOf(true, false, false, true)
    private val CORNER_V2 = booleanArrayOf(false, false, true, true)
    private val texU = FloatArray(6)
    private val texV = FloatArray(3)

    /** One box through [full]: thickness on x/z and length on y about the joint, UVs from the unscaled box. */
    private fun emitBox(out: BufferBuilder, pose: Matrix4f, view: SeaView, box: FloatArray, shaded: Boolean) {
        val fx = box[1] * drawThick
        val fy = box[2] * drawLen
        val fz = box[3] * drawThick
        val dx = box[4] * drawThick
        val dy = box[5] * drawLen
        val dz = box[6] * drawThick
        val sx = box[4]
        val sy = box[5]
        val sz = box[6]
        val u = box[7]
        val v = box[8]
        texU[0] = u; texU[1] = u + sz; texU[2] = u + sz + sx; texU[3] = u + sz + sx + sx
        texU[4] = u + sz + sx + sz; texU[5] = u + sz + sx + sz + sx
        texV[0] = v; texV[1] = v + sz; texV[2] = v + sz + sy
        val texel = 1f / TentacleModel.TEXTURE_SIZE
        for (f in 0 until 6) {
            val n = FACE_NORMAL[f]
            val shade = if (shaded) {
                full.transformDirection(nrm.set(n[0], n[1], n[2])).normalize()
                val ndot = nrm.x * TENT_LIGHT_X + nrm.y * TENT_LIGHT_Y + nrm.z * TENT_LIGHT_Z
                TENT_AMBIENT + (1f - TENT_AMBIENT) * maxOf(0f, ndot)
            } else {
                1f
            }
            val c = shade * drawTint
            val uv = FACE_UV[f]
            for (q in 0 until 4) {
                val corner = CORNER[FACE_CORNERS[f][q]]
                full.transformPosition(pos.set((fx + corner[0] * dx) / 16f, (fy + corner[1] * dy) / 16f, (fz + corner[2] * dz) / 16f))
                val above = pos.y + view.depth - drawWaterY
                val a = ((if (shaded) drawAlpha else drawGlowAlpha) * tentWaterAlpha(above)).toFloat()
                val aboveEnc = ((if (drawCollar) above.coerceIn(-ABOVE_CAP, ABOVE_CAP) else ABOVE_CAP) + ABOVE_OFFSET) * ABOVE_STEPS
                val s = drawScale
                out.vertex(pose, pos.x * s, pos.y * s, pos.z * s)
                    .color(c, c, c, a)
                    .uv(
                        texU[if (CORNER_U2[q]) uv[2] else uv[0]] * texel,
                        texV[if (CORNER_V2[q]) uv[3] else uv[1]] * texel,
                    )
                    .uv2(aboveEnc.toInt(), drawHaze)
                    .endVertex()
            }
        }
    }

    /** UVs are in range, so CLAMP; NEAREST with no mips, or the emissive glow gets a dark halo. */
    private fun bindTentacleTexture(tex: ResourceLocation) {
        RenderSystem.setShaderTexture(0, tex)
        val t = Minecraft.getInstance().textureManager.getTexture(tex)
        RenderSystem.bindTexture(t.id)
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE)
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE)
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST)
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST)
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, 0)
    }
}
