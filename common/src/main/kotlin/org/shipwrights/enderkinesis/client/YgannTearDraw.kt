package org.shipwrights.enderkinesis.client

import com.mojang.blaze3d.shaders.BlendMode
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.blaze3d.vertex.BufferBuilder
import com.mojang.blaze3d.vertex.BufferUploader
import com.mojang.blaze3d.vertex.DefaultVertexFormat
import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.VertexFormat
import dev.architectury.event.events.client.ClientReloadShadersEvent
import net.minecraft.Util
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.ShaderInstance
import org.joml.Matrix4f
import org.shipwrights.enderkinesis.EnderkinesisMod
import org.shipwrights.enderkinesis.dimension.YgannSeaEvent
import org.shipwrights.enderkinesis.dimension.tearLift
import org.shipwrights.enderkinesis.util.smoothstep
import java.util.function.Supplier
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The Lantern Rise tear look (preview look "tear": O5 trail, O6 pool and reflection, S1 size, eye cue).
 * The sky pass draws everything dome-projected; near tears move to the world pass, so ships and blocks hide them.
 * Render thread only.
 */
internal object YgannTearDraw {

    // Texture means (crepusculite_glass 133/82/89, crepusculite_block 182/132/139) at full brightness; the
    // core is the block's brightest tenth (251/214/220). Twins in rendertype_ygann_tear.fsh and the sea pools.
    private const val TEAR_DEEP_R = 0.90
    private const val TEAR_DEEP_G = 0.555
    private const val TEAR_DEEP_B = 0.60
    private const val TEAR_PINK_R = 0.95
    private const val TEAR_PINK_G = 0.69
    private const val TEAR_PINK_B = 0.73
    private const val TEAR_CORE_R = 0.98f
    private const val TEAR_CORE_G = 0.84f
    private const val TEAR_CORE_B = 0.86f

    private const val STYLE_GLOW = 1
    private const val STYLE_TRAIL = 5
    private const val STYLE_STREAK = 7
    private const val STYLE_RING = 9

    private const val SURFACE_BLEND = 18.0
    private const val HAZE_LEN = 2400.0
    private const val DIST_GROW = 0.0028
    private const val HALO = 2.6
    private const val MIN_PX = 1.0
    private const val TRAIL_SEGMENTS = 9
    /** A sharp turn widens its mitre at most 1 / this. */
    private const val MITRE_MIN_COS = 0.35
    private const val POOL_MAX = 16
    /** Tears nearer than this (blocks, capped by the far plane) draw in the world pass. */
    private const val NEAR_MAX = 192.0
    private const val NEAR_FAR_PLANE_FRAC = 0.45
    /** The hand-over from the world pass to the sky pass starts at this share of the near range. */
    private const val NEAR_FADE_FRAC = 0.7

    private var shader: ShaderInstance? = null
    private val shaderSupplier: Supplier<ShaderInstance> = Supplier { checkNotNull(shader) }
    private val OPAQUE_BLEND = BlendMode()
    // A 1.20.1 BufferBuilder holds native memory that is never freed, so one for the session.
    private val buffer: BufferBuilder by lazy { BufferBuilder(256 * 1024) }

    private lateinit var pose: Matrix4f
    private var camX = 0.0
    private var camY = 0.0
    private var camZ = 0.0
    private var trueCamY = 0.0
    /** 0 = world pass (true positions); else every vertex goes to this radius from the eye. */
    private var domeR = 0.0
    private var pxPerBlock = 0.0
    private var nearStart = 0.0
    private var nearEnd = 0.0
    private var leftX = 0.0
    private var leftY = 0.0
    private var leftZ = 0.0
    private var upX = 0.0
    private var upY = 0.0
    private var upZ = 0.0

    private var paintR = 0f
    private var paintG = 0f
    private var paintB = 0f
    private var paintSeed = 0f
    private var paintCode = 0
    private var paintI = 0

    private val trailX = DoubleArray(TRAIL_SEGMENTS + 1)
    private val trailY = DoubleArray(TRAIL_SEGMENTS + 1)
    private val trailZ = DoubleArray(TRAIL_SEGMENTS + 1)
    private val jointLX = DoubleArray(TRAIL_SEGMENTS + 1)
    private val jointLY = DoubleArray(TRAIL_SEGMENTS + 1)
    private val jointLZ = DoubleArray(TRAIL_SEGMENTS + 1)
    private val jointRX = DoubleArray(TRAIL_SEGMENTS + 1)
    private val jointRY = DoubleArray(TRAIL_SEGMENTS + 1)
    private val jointRZ = DoubleArray(TRAIL_SEGMENTS + 1)
    private val sideA = DoubleArray(3)
    private val sideB = DoubleArray(3)

    private val poolX = FloatArray(POOL_MAX)
    private val poolZ = FloatArray(POOL_MAX)
    private val poolShape = FloatArray(POOL_MAX)
    private val poolI = FloatArray(POOL_MAX)
    private var poolCount = 0
    private val poolNames = Array(POOL_MAX) { "Tear$it" }

    fun init() {
        ClientReloadShadersEvent.EVENT.register { provider, sink ->
            sink.registerShader(
                ShaderInstance(
                    namespacedShaderProvider(provider, EnderkinesisMod.MOD_ID),
                    "rendertype_ygann_tear",
                    DefaultVertexFormat.POSITION_COLOR_TEX_LIGHTMAP,
                ),
            ) { instance -> shader = instance }
        }
    }

    private fun active(): Boolean =
        YgannSeaEventClock.active == YgannSeaEvent.LANTERN_RISE && YgannTearClient.viewCount + flashCount() > 0

    private fun flashCount(): Int {
        val now = Util.getMillis()
        var n = 0
        for (k in 0 until YgannTearClient.FLASHES) if (YgannTearClient.flashAge(k, now) >= 0.0) n++
        return n
    }

    // ---- per-pass setup

    private fun setup(mc: Minecraft, pose: Matrix4f, camX: Double, camY: Double, camZ: Double, trueCamY: Double, domeR: Double) {
        this.pose = pose
        this.camX = camX
        this.camY = camY
        this.camZ = camZ
        this.trueCamY = trueCamY
        this.domeR = domeR
        val tanV = 1.0 / abs(RenderSystem.getProjectionMatrix().m11().toDouble())
        pxPerBlock = 2.0 * tanV / max(1, mc.window.height)
        nearEnd = min(NEAR_MAX, mc.options.effectiveRenderDistance * 64.0 * NEAR_FAR_PLANE_FRAC)
        nearStart = nearEnd * NEAR_FADE_FRAC
        val camera = mc.gameRenderer.mainCamera
        leftX = camera.leftVector.x().toDouble()
        leftY = camera.leftVector.y().toDouble()
        leftZ = camera.leftVector.z().toDouble()
        upX = camera.upVector.x().toDouble()
        upY = camera.upVector.y().toDouble()
        upZ = camera.upVector.z().toDouble()
    }

    /** Share of a tear at true distance [d] that the world pass draws. */
    private fun nearWeight(d: Double): Double = 1.0 - smoothstep(nearStart, nearEnd, d)

    private fun trueDistance(x: Double, y: Double, z: Double): Double {
        val dx = x - camX
        val dy = y - trueCamY
        val dz = z - camZ
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    // ---- sky pass

    /**
     * [over] false: the parts under the waves, before the grid. True: the parts in the air and on the sea, after
     * the grid and the haze. [camY] is the sky pass eye height (sea y + live foreshorten depth).
     */
    @Suppress("LongParameterList") // Scalars, so the per-frame call does not allocate.
    fun drawSky(
        pose: Matrix4f, camX: Double, camY: Double, camZ: Double, trueCamY: Double, domeR: Double, over: Boolean,
        gridOpacity: Float, gridFadeStart: Double, gridFadeEnd: Double,
    ) {
        val s0 = shader ?: return
        if (!active()) return
        val mc = Minecraft.getInstance()
        setup(mc, pose, camX, camY, camZ, trueCamY, domeR)
        begin(s0)
        val elapsed = YgannSeaEventClock.frame.elapsed
        for (k in 0 until YgannTearClient.viewCount) {
            val v = YgannTearClient.views[k]
            val s = v.s
            if (s.life < 0.3) cue(v, over, gridOpacity, gridFadeStart, gridFadeEnd)
            val above = s.y - v.seaY
            val air = smoothstep(0.0, SURFACE_BLEND, above)
            val part = if (over) air else 1.0 - air
            if (part <= 0.0) continue
            val rx = s.x - camX
            val ry = s.y - camY
            val rz = s.z - camZ
            val dist = sqrt(rx * rx + rz * rz)
            val d3 = sqrt(rx * rx + ry * ry + rz * rz)
            val hz = air * (1.0 - exp(-d3 / HAZE_LEN))
            var i = s.intensity * part * (1.0 - 0.75 * hz)
            if (!over) {
                val gridOver = gridOpacity * (1.0 - smoothstep(gridFadeStart, gridFadeEnd, dist))
                i *= min(5.0, 1.0 / (1.0 - gridOver)) * 0.8
            }
            val sky = if (over) i * (1.0 - nearWeight(trueDistance(s.x, s.y, s.z))) else i
            setColour(s.rise, s.h)
            if (sky >= 0.003) headAndTrail(v, rx, ry, rz, d3, sky, over, elapsed)
            if (over && above > 0.0 && i >= 0.003) streak(v, d3, above, i)
        }
        drawFlashes(far = true)
        end()
    }

    /** The eye brightens as its tear leaves (under the grid); a thin ring spreads on the water (over it). */
    private fun cue(v: TearView, over: Boolean, gridOpacity: Float, gridFadeStart: Double, gridFadeEnd: Double) {
        val life = v.s.life
        val k = smoothstep(0.0, 0.05, life) * (1.0 - smoothstep(0.12, 0.3, life))
        if (k <= 0.0) return
        val ex = v.eyeX - camX
        val ez = v.eyeZ - camZ
        if (!over) {
            val gridOver = gridOpacity * (1.0 - smoothstep(gridFadeStart, gridFadeEnd, sqrt(ex * ex + ez * ez)))
            paint(TEAR_CORE_R, TEAR_CORE_G, TEAR_CORE_B, 0f, STYLE_GLOW, 0.3, k * 0.9 / (1.0 - gridOver) * 0.8)
            bill(ex, v.seaY - SEA_EYE_SUBMERGE - camY, ez, 3.2, 3.2)
        } else {
            setColour(0.3, v.s.h)
            paint(paintR, paintG, paintB, paintSeed, STYLE_RING, 0.85, k * 0.55)
            flat(ex, v.seaY - camY, ez, 4.0 + life * 60.0)
        }
    }

    // ---- world pass

    /** AFTER_TRANSLUCENT: the near tears at their true place, so blocks and ships in front hide them. */
    fun renderWorld(poseStack: PoseStack, camX: Double, camY: Double, camZ: Double) {
        val s0 = shader ?: return
        val mc = Minecraft.getInstance()
        val level = mc.level ?: return
        if (!YgannSky.isShown(level) || !active()) return
        setup(mc, poseStack.last().pose(), camX, camY, camZ, camY, 0.0)
        RenderSystem.enableBlend()
        RenderSystem.enableDepthTest()
        RenderSystem.depthMask(false)
        RenderSystem.disableCull()
        begin(s0)
        val elapsed = YgannSeaEventClock.frame.elapsed
        for (k in 0 until YgannTearClient.viewCount) {
            val v = YgannTearClient.views[k]
            val s = v.s
            val rx = s.x - camX
            val ry = s.y - camY
            val rz = s.z - camZ
            val d3 = sqrt(rx * rx + ry * ry + rz * rz)
            if (d3 >= nearEnd) continue
            val air = smoothstep(0.0, SURFACE_BLEND, s.y - v.seaY)
            val hz = air * (1.0 - exp(-d3 / HAZE_LEN))
            val i = s.intensity * air * (1.0 - 0.75 * hz) * nearWeight(d3)
            if (i < 0.003) continue
            setColour(s.rise, s.h)
            headAndTrail(v, rx, ry, rz, d3, i, true, elapsed)
        }
        drawFlashes(far = false)
        end()
        OPAQUE_BLEND.apply()
        RenderSystem.enableCull()
        RenderSystem.depthMask(true)
        RenderSystem.defaultBlendFunc()
        RenderSystem.disableBlend()
    }

    // ---- shared look terms

    /** Head glow; in the air also the light trail down the lift curve (no position history). */
    @Suppress("LongParameterList")
    private fun headAndTrail(v: TearView, rx: Double, ry: Double, rz: Double, d3: Double, i: Double, over: Boolean, elapsed: Double) {
        val s = v.s
        val rad = s.radius + d3 * DIST_GROW
        val floorB = MIN_PX * d3 * pxPerBlock
        val hs = max(rad * HALO, floorB * 3.0)
        paint(paintR, paintG, paintB, paintSeed, STYLE_GLOW, (floorB / hs * 1.2).coerceIn(0.2, 0.45), i)
        bill(rx, ry, rz, hs, hs)
        if (!over) return
        val w = max(rad * 0.9, floorB * 1.1)
        val baseY = v.seaY - SEA_EYE_SUBMERGE - camY
        trailX[0] = rx
        trailY[0] = ry
        trailZ[0] = rz
        var joints = 1
        for (k in 1..TRAIL_SEGMENTS) {
            val lift = tearLift(s.life - k * 0.014)
            if (lift - SEA_EYE_SUBMERGE < -4.0) break
            trailX[k] = rx - sin(elapsed * 0.2 + s.h * 6.0 - k * 0.4) * 1.2 * k
            trailY[k] = baseY + lift
            trailZ[k] = rz - cos(elapsed * 0.17 + s.h2 * 6.0 - k * 0.4) * 1.2 * k
            joints++
        }
        if (joints < 2) return
        paint(paintR, paintG, paintB, paintSeed, STYLE_TRAIL, 0.0, i)
        strip(joints, w)
    }

    /** The wavering reflection on the sea under a low tear. */
    private fun streak(v: TearView, d3: Double, above: Double, i: Double) {
        val s = v.s
        val rad = s.radius + d3 * DIST_GROW
        val floorB = MIN_PX * d3 * pxPerBlock
        val rw = max(rad * 1.2, floorB * 1.6)
        val rh = rw * 3.0 + above * 0.06
        paint(paintR, paintG, paintB, paintSeed, STYLE_STREAK, 0.0, i * 0.45 * exp(-above / 300.0))
        bill(s.x - camX, v.seaY - above * 0.35 - camY, s.z - camZ, rw, rh)
    }

    /** [far]: the sky pass share; else the world pass share. */
    private fun drawFlashes(far: Boolean) {
        val now = Util.getMillis()
        for (k in 0 until YgannTearClient.FLASHES) {
            val age = YgannTearClient.flashAge(k, now)
            if (age < 0.0) continue
            val x = YgannTearClient.flashX(k)
            val y = YgannTearClient.flashY(k)
            val z = YgannTearClient.flashZ(k)
            val near = nearWeight(trueDistance(x, y, z))
            val share = if (far) 1.0 - near else near
            if (share <= 0.0) continue
            val rx = x - camX
            val ry = y - camY
            val rz = z - camZ
            val d3 = sqrt(rx * rx + ry * ry + rz * rz)
            val rad = 0.8 + d3 * DIST_GROW
            val hs = max(rad * HALO, MIN_PX * d3 * pxPerBlock * 3.0) * (1.0 + 3.0 * age)
            setColour(1.0, 0.0)
            paint(paintR, paintG, paintB, 0f, STYLE_GLOW, 0.3, 1.2 * (1.0 - age) * (1.0 - age) * share)
            bill(rx, ry, rz, hs, hs)
        }
    }

    // ---- pools (a sea-shader term)

    /** The 16 brightest pools of light that low tears throw on the sea. Run before the sea uniforms are set. */
    fun preparePools(camX: Double, camY: Double, camZ: Double) {
        poolCount = 0
        if (YgannSeaEventClock.active != YgannSeaEvent.LANTERN_RISE) return
        for (k in 0 until YgannTearClient.viewCount) {
            val v = YgannTearClient.views[k]
            val s = v.s
            val above = s.y - v.seaY
            if (above <= 0.0) continue
            val air = smoothstep(0.0, SURFACE_BLEND, above)
            val dx = s.x - camX
            val dy = s.y - camY
            val dz = s.z - camZ
            val hz = air * (1.0 - exp(-sqrt(dx * dx + dy * dy + dz * dz) / HAZE_LEN))
            val ip = s.intensity * air * (1.0 - 0.75 * hz) * 0.55 * exp(-above / 120.0)
            if (ip < 0.003) continue
            insertPool(s.x.toFloat(), s.z.toFloat(), (6.0 + above * 0.3).toInt() + min(s.rise, 0.999).toFloat(), ip.toFloat())
        }
    }

    /** Keeps the list sorted by strength, brightest first; at most [POOL_MAX] shifts per insert. */
    private fun insertPool(x: Float, z: Float, shape: Float, i: Float) {
        var at = poolCount
        while (at > 0 && poolI[at - 1] < i) at--
        if (at >= POOL_MAX) return
        val last = min(poolCount, POOL_MAX - 1)
        for (j in last downTo at + 1) {
            poolX[j] = poolX[j - 1]
            poolZ[j] = poolZ[j - 1]
            poolShape[j] = poolShape[j - 1]
            poolI[j] = poolI[j - 1]
        }
        poolX[at] = x
        poolZ[at] = z
        poolShape[at] = shape
        poolI[at] = i
        if (poolCount < POOL_MAX) poolCount++
    }

    /** Tear0..15: x, z, floor = pool radius (blocks) + fraction = rise, strength. */
    fun setPoolUniforms(sea: ShaderInstance) {
        for (k in 0 until poolCount) sea.safeGetUniform(poolNames[k]).set(poolX[k], poolZ[k], poolShape[k], poolI[k])
        sea.safeGetUniform("TearCount").set(poolCount.toFloat())
        sea.safeGetUniform("TearTime").set(shaderTime())
    }

    // ---- emit

    private fun shaderTime(): Float = ((Util.getMillis() % 3_600_000L) / 1000.0).toFloat()

    private fun begin(s: ShaderInstance) {
        s.safeGetUniform("TearTime").set(shaderTime())
        RenderSystem.setShader(shaderSupplier)
        buffer.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR_TEX_LIGHTMAP)
    }

    private fun end() {
        val rendered = buffer.endOrDiscardIfEmpty() ?: return
        BufferUploader.drawWithShader(rendered)
    }

    /** Crepusculite pink: the hue of crepusculite_glass low in the rise, of crepusculite_block high up. */
    private fun setColour(rise: Double, seed: Double) {
        paintR = (TEAR_DEEP_R + (TEAR_PINK_R - TEAR_DEEP_R) * rise).toFloat()
        paintG = (TEAR_DEEP_G + (TEAR_PINK_G - TEAR_DEEP_G) * rise).toFloat()
        paintB = (TEAR_DEEP_B + (TEAR_PINK_B - TEAR_DEEP_B) * rise).toFloat()
        paintSeed = seed.toFloat()
    }

    /** Style and par share one UV2 short (style × 1000 + par × 999); the other holds the intensity × 1000. */
    @Suppress("LongParameterList")
    private fun paint(r: Float, g: Float, b: Float, seed: Float, style: Int, par: Double, intensity: Double) {
        paintR = r
        paintG = g
        paintB = b
        paintSeed = seed
        paintCode = style * 1000 + (par.coerceIn(0.0, 1.0) * 999.0).toInt()
        paintI = (intensity * 1000.0).coerceIn(0.0, 32000.0).toInt()
    }

    private fun bill(cx: Double, cy: Double, cz: Double, sx: Double, sy: Double) {
        corner(cx, cy, cz, -sx, -sy, -1f, -1f)
        corner(cx, cy, cz, sx, -sy, 1f, -1f)
        corner(cx, cy, cz, sx, sy, 1f, 1f)
        corner(cx, cy, cz, -sx, sy, -1f, 1f)
    }

    private fun corner(cx: Double, cy: Double, cz: Double, a: Double, b: Double, u: Float, v: Float) {
        vertex(cx + leftX * a + upX * b, cy + leftY * a + upY * b, cz + leftZ * a + upZ * b, u, v)
    }

    private fun flat(cx: Double, cy: Double, cz: Double, s: Double) {
        vertex(cx - s, cy, cz - s, -1f, -1f)
        vertex(cx + s, cy, cz - s, 1f, -1f)
        vertex(cx + s, cy, cz + s, 1f, 1f)
        vertex(cx - s, cy, cz + s, -1f, 1f)
    }

    /**
     * The trail as one camera-facing strip: the segments share their joint vertices, so no joint overlaps
     * (additive light would double there) or leaves a gap. Each joint is mitred between its two segments.
     * A segment with no length stops the strip before any vertex goes out.
     */
    private fun strip(joints: Int, w: Double) {
        var prevAfter = false
        for (k in 0 until joints) {
            // The side of the segment before and after joint k; an end joint has only one.
            // The side before joint k is the side after joint k - 1, so it is carried, not computed again.
            val before = k > 0 && prevAfter
            if (before) sideB.copyInto(sideA)
            val after = k < joints - 1 && segmentSide(k, sideB)
            prevAfter = after
            var mx: Double
            var my: Double
            var mz: Double
            var scale = 1.0
            if (before && after) {
                mx = sideA[0] + sideB[0]
                my = sideA[1] + sideB[1]
                mz = sideA[2] + sideB[2]
                val l = sqrt(mx * mx + my * my + mz * mz)
                if (l < 1e-6) {
                    mx = sideB[0]
                    my = sideB[1]
                    mz = sideB[2]
                } else {
                    mx /= l
                    my /= l
                    mz /= l
                    scale = 1.0 / max(MITRE_MIN_COS, mx * sideB[0] + my * sideB[1] + mz * sideB[2])
                }
            } else if (!before && !after) {
                return
            } else {
                val side = if (after) sideB else sideA
                mx = side[0]
                my = side[1]
                mz = side[2]
            }
            val half = w * (1.0 - 0.06 * k) * scale
            jointLX[k] = trailX[k] - mx * half
            jointLY[k] = trailY[k] - my * half
            jointLZ[k] = trailZ[k] - mz * half
            jointRX[k] = trailX[k] + mx * half
            jointRY[k] = trailY[k] + my * half
            jointRZ[k] = trailZ[k] + mz * half
        }
        for (k in 0 until joints - 1) {
            val va = (k.toDouble() / TRAIL_SEGMENTS).toFloat()
            val vb = ((k + 1).toDouble() / TRAIL_SEGMENTS).toFloat()
            vertex(jointLX[k], jointLY[k], jointLZ[k], -1f, va)
            vertex(jointRX[k], jointRY[k], jointRZ[k], 1f, va)
            vertex(jointRX[k + 1], jointRY[k + 1], jointRZ[k + 1], 1f, vb)
            vertex(jointLX[k + 1], jointLY[k + 1], jointLZ[k + 1], -1f, vb)
        }
    }

    /** Unit side of segment [k] (joint k to k + 1), across the segment and the view ray; false when degenerate. */
    private fun segmentSide(k: Int, out: DoubleArray): Boolean {
        val dx = trailX[k + 1] - trailX[k]
        val dy = trailY[k + 1] - trailY[k]
        val dz = trailZ[k + 1] - trailZ[k]
        val cx = (trailX[k] + trailX[k + 1]) * 0.5
        val cy = (trailY[k] + trailY[k + 1]) * 0.5
        val cz = (trailZ[k] + trailZ[k + 1]) * 0.5
        val sx = dy * cz - dz * cy
        val sy = dz * cx - dx * cz
        val sz = dx * cy - dy * cx
        val l = sqrt(sx * sx + sy * sy + sz * sz)
        if (l < 1e-6) return false
        out[0] = sx / l
        out[1] = sy / l
        out[2] = sz / l
        return true
    }

    /**
     * Camera-relative point; the sky pass pulls it in along its screen direction by the tentacles' dome map, so the
     * tentacle depth test orders the two by true distance.
     */
    private fun vertex(x: Double, y: Double, z: Double, u: Float, v: Float) {
        var px = x
        var py = y
        var pz = z
        if (domeR > 0.0) {
            val scale = domeR / (sqrt(x * x + y * y + z * z) + YgannSeaTentacles.DEPTH_SQUEEZE)
            px *= scale
            py *= scale
            pz *= scale
        }
        buffer.vertex(pose, px.toFloat(), py.toFloat(), pz.toFloat())
            .color(paintR, paintG, paintB, paintSeed)
            .uv(u, v)
            .uv2(paintCode, paintI)
            .endVertex()
    }
}
