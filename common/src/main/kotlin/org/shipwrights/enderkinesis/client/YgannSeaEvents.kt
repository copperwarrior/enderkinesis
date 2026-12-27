package org.shipwrights.enderkinesis.client

import net.minecraft.client.renderer.ShaderInstance
import org.shipwrights.enderkinesis.dimension.DRUM_SWELLS
import org.shipwrights.enderkinesis.dimension.SeaEventPlacement
import org.shipwrights.enderkinesis.dimension.YgannSeaEvent
import org.shipwrights.enderkinesis.dimension.drumEnvelope
import org.shipwrights.enderkinesis.dimension.drumFront
import org.shipwrights.enderkinesis.dimension.drumSwellWeight
import org.shipwrights.enderkinesis.dimension.tendril.TENDRIL_COUNT
import org.shipwrights.enderkinesis.dimension.tendril.TendrilPlans
import org.shipwrights.enderkinesis.dimension.tendril.YGANN_TENDRIL
import org.shipwrights.enderkinesis.dimension.tendril.baseHalfWidth
import org.shipwrights.enderkinesis.dimension.tendril.tendrilBubbles
import org.shipwrights.enderkinesis.dimension.tendril.tendrilDark
import org.shipwrights.enderkinesis.dimension.tendril.tendrilFoam
import org.shipwrights.enderkinesis.dimension.tendril.tendrilRings
import org.shipwrights.enderkinesis.util.smoothstep
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

// Rare sea events of the Ygann Abyss. The server picks them (YgannSeaEventSchedule); the client runs them.
// seaEventSample has twins: seaEvent in rendertype_ygann_writhing_sea.fsh and events() in rendertype_ygann_sky.fsh.

/** World frame of the running event. */
internal class SeaEventFrame : SeaEventPlacement() {
    var event: YgannSeaEvent? = null
    var startTime = 0.0
    var phase = 0.0
    var elapsed = 0.0
}

/** Height-field change at one point; [reset] is no event. */
internal class SeaEventSample {
    var hMul = 1.0
    var hAdd = 0.0
    var warpX = 0.0
    var warpZ = 0.0

    fun reset() {
        hMul = 1.0
        hAdd = 0.0
        warpX = 0.0
        warpZ = 0.0
    }
}

private fun envelope(p: Double, a: Double, b: Double, c: Double, d: Double): Double =
    smoothstep(a, b, p) * (1.0 - smoothstep(c, d, p))

internal fun SeaEventFrame.sample(wx: Double, wz: Double, out: SeaEventSample) {
    out.reset()
    when (event) {
        YgannSeaEvent.PASSING -> samplePassing(wx, wz, out)
        YgannSeaEvent.DEEP_DRUM -> out.hAdd = drumHeight(wx, wz)
        YgannSeaEvent.TENDRIL_RISE -> sampleTendrils(wx, wz, out)
        else -> {}
    }
}

private const val PASSING_LENGTH = 1150.0
private const val PASSING_TRAVEL = 1500.0

/** A long body under the sea: calm above it, and its sway pushes the swell aside. */
private fun SeaEventFrame.samplePassing(wx: Double, wz: Double, out: SeaEventSample) {
    val qx = wx - originX
    val qz = wz - originZ
    val along = qx * axisX + qz * axisZ
    val across = -qx * axisZ + qz * axisX
    val s = -PASSING_TRAVEL + 2.0 * PASSING_TRAVEL * phase - along
    if (s <= -200.0 || s >= PASSING_LENGTH + 200.0 || abs(across) >= 420.0) return
    val sway = 40.0 + 95.0 * (s / PASSING_LENGTH).coerceIn(0.0, 1.0)
    val y0 = sway * sin(s * 0.0055 - elapsed * 0.35) * smoothstep(0.0, 250.0, s)
    val taper = smoothstep(-40.0, 160.0, s) * (1.0 - smoothstep(PASSING_LENGTH * 0.45, PASSING_LENGTH, s))
    val width = (70.0 + 80.0 * taper) * (0.85 + 0.3 * seaValueNoise(s / 90.0, across / 90.0, 98))
    val d = abs(across - y0)
    val env = envelope(phase, 0.0, 0.15, 0.85, 1.0)
    val mask = (1.0 - smoothstep(0.15 * width, width, d)) * taper * env
    val push = Math.signum(across - y0) * (1.0 - smoothstep(width, width * 2.6, d)) * taper * env * 38.0
    out.hMul = 1.0 - 0.65 * mask
    out.warpX = -axisZ * push
    out.warpZ = axisX * push
}

/** Three long swells from a source 3.5 km away; noise along the crest breaks them. */
private fun SeaEventFrame.drumHeight(wx: Double, wz: Double): Double {
    val sx = wx - drumSourceX()
    val sz = wz - drumSourceZ()
    val ds = sqrt(sx * sx + sz * sz)
    var add = 0.0
    for (i in 0 until DRUM_SWELLS) {
        val x = ds - drumFront(i, elapsed)
        if (abs(x) > 600.0) continue
        val k = x / 170.0
        add += exp(-k * k) * cos(x / 150.0 * 2.0 * Math.PI) * drumSwellWeight(i)
    }
    if (add == 0.0) return 0.0
    val broken = 0.45 + 0.9 * seaValueNoise(atan2(sz, sx) * 260.0, elapsed * 0.05, 111)
    return 9.0 * add * broken * drumEnvelope(phase)
}

/** The rings and wake collar push the sea out from each body. Only the warp: the sample has no darkening. */
private fun SeaEventFrame.sampleTendrils(wx: Double, wz: Double, out: SeaEventSample) {
    val plan = TendrilPlans.client ?: return
    val rings = tendrilRings(elapsed)
    val foamK = tendrilFoam(elapsed)
    for (i in plan.tendrils.indices) {
        val spec = plan.tendrils[i]
        val rad = YGANN_TENDRIL.rig.baseHalfWidth(spec)
        val dx = wx - spec.x
        val dz = wz - spec.z
        val r = sqrt(dx * dx + dz * dz)
        if (r > 8.0 * rad) continue
        val inv = 1.0 / maxOf(r, 1e-3)
        val nx = dx * inv
        val nz = dz * inv
        var push = 0.0
        if (rings > 0.0) {
            val jn = seaValueNoise(nx * 3.0 + i * 9.0, nz * 3.0 + i * 9.0, 161)
            val ph = r / (0.6 * rad) - elapsed * 0.5 + 0.35 * jn + i * 1.7
            val env = smoothstep(0.2 * rad, 0.9 * rad, r) * exp(-r / (2.4 * rad))
            push += cos(2.0 * Math.PI * ph) * env * rings * 5.0
        }
        if (foamK > 0.0) {
            val x = (r - 1.1 * rad) / (0.4 * rad)
            push += exp(-x * x) * foamK * 4.0
        }
        out.warpX += nx * push
        out.warpZ += nz * push
    }
}

private val TENDRIL_UNIFORMS = arrayOf("Tendril0", "Tendril1", "Tendril2")

/** The Tendril Rise term of the sea shader; zero bases turn it off. */
internal fun ShaderInstance.setTendrilUniforms(ev: SeaEventFrame) {
    val plan = if (ev.event == YgannSeaEvent.TENDRIL_RISE) TendrilPlans.client else null
    val t = ev.elapsed
    val foam = tendrilFoam(t).toFloat()
    for (i in 0 until TENDRIL_COUNT) {
        val spec = plan?.tendrils?.getOrNull(i)
        if (spec == null) {
            safeGetUniform(TENDRIL_UNIFORMS[i]).set(0f, 0f, 0f, 0f)
        } else {
            safeGetUniform(TENDRIL_UNIFORMS[i])
                .set(spec.x.toFloat(), spec.z.toFloat(), YGANN_TENDRIL.rig.baseHalfWidth(spec).toFloat(), foam)
        }
    }
    if (plan == null) {
        safeGetUniform("TendrilFx").set(0f, 0f, 0f, 1f)
    } else {
        safeGetUniform("TendrilFx").set(tendrilRings(t).toFloat(), tendrilBubbles(t).toFloat(), tendrilDark(t).toFloat(), 1f)
    }
}
