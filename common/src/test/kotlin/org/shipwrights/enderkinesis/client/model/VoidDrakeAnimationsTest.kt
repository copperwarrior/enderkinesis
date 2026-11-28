package org.shipwrights.enderkinesis.client.model

import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import net.minecraft.client.animation.AnimationChannel
import net.minecraft.client.animation.AnimationDefinition
import org.joml.Vector3f
import org.junit.jupiter.api.Test
import kotlin.math.cos
import kotlin.math.sin

class VoidDrakeAnimationsTest {

    /** The baked LINEAR channel value at [seconds], in degrees for rotation. */
    private fun sample(clip: AnimationDefinition, bone: String, target: AnimationChannel.Target, seconds: Float): DoubleArray {
        val channel = clip.boneAnimations().getValue(bone).first { it.target() == target }
        val keys = channel.keyframes()
        val i = keys.indexOfLast { it.timestamp() <= seconds }.coerceAtLeast(0)
        val a = keys[i]
        val b = keys[minOf(i + 1, keys.size - 1)]
        val f = if (b.timestamp() > a.timestamp()) (seconds - a.timestamp()) / (b.timestamp() - a.timestamp()) else 0f
        val v = a.target().lerp(b.target(), f, Vector3f())
        return doubleArrayOf(Math.toDegrees(v.x.toDouble()), Math.toDegrees(v.y.toDouble()), Math.toDegrees(v.z.toDouble()))
    }

    private fun molangCos(deg: Double) = cos(Math.toRadians(deg))
    private fun molangSin(deg: Double) = sin(Math.toRadians(deg))

    @Test
    fun `flying wing matches its Molang with the Java export signs`() {
        // flying left_wing rotation: x = 2*Math.cos(t*144-90), z = 20*Math.cos(t*144); Java rotation is (-x, -y, z).
        val t = 0.5
        val v = sample(VoidDrakeAnimations.flying, "left_wing", AnimationChannel.Targets.ROTATION, t.toFloat())
        v[0] shouldBe (-2 * molangCos(t * 144 - 90) plusOrMinus TOLERANCE)
        v[2] shouldBe (20 * molangCos(t * 144) plusOrMinus TOLERANCE)
    }

    @Test
    fun `bite body sway bakes variable wind_sway at its mean`() {
        // body y = wind_sway * (sin(t*144) * 2.5 + sin(t*72) * 0.4), wind_sway = 0.85, negated for Java.
        val t = 0.5
        val v = sample(VoidDrakeAnimations.flyingBiteLeft, "body", AnimationChannel.Targets.ROTATION, t.toFloat())
        val expected = -0.85 * (molangSin(t * 144) * 2.5 + molangSin(t * 72) * 0.4)
        v[1] shouldBe (expected plusOrMinus TOLERANCE)
    }

    @Test
    fun `flying bites keep only the bite and the base loops loop`() {
        VoidDrakeAnimations.flyingBiteLeft.lengthInSeconds().toDouble() shouldBe (2.0 plusOrMinus 1e-6)
        VoidDrakeAnimations.flying.looping() shouldBe true
        VoidDrakeAnimations.flyingBiteLeft.looping() shouldBe false
        VoidDrakeAnimations.flyingFast.looping() shouldBe true
    }

    @Test
    fun `walk weight follows walk speed and the stride follows walk position`() {
        VoidDrakeModel.walkWeight(0f).toDouble() shouldBe (0.0 plusOrMinus 1e-6)
        VoidDrakeModel.walkWeight(0.2f).toDouble() shouldBe (0.5 plusOrMinus 1e-6)
        VoidDrakeModel.walkWeight(1f).toDouble() shouldBe (1.0 plusOrMinus 1e-6)
        VoidDrakeModel.walkMillis(0f) shouldBe 0L
        (VoidDrakeModel.walkMillis(2f) > VoidDrakeModel.walkMillis(1f)) shouldBe true
    }

    private companion object {
        // The bake keeps every curve within 0.15 degrees; float keyframes add a little.
        const val TOLERANCE = 0.2
    }
}
