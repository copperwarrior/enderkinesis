package org.shipwrights.enderkinesis.client

import kotlin.math.PI
import kotlin.math.sin

/** The long breath: one sky tide over this many seconds of client time. */
internal const val SKY_BREATH_PERIOD_SEC: Double = 2220.0

/** The sky shader gets its time modulo this, so a float keeps 0.01 s steps after weeks of uptime. */
internal const val SKY_SHADER_TIME_WRAP: Double = 65536.0

/** 0 at low tide, 1 at high tide. [tSec] is client wall-clock seconds. */
internal fun skyBreath(tSec: Double): Double = 0.5 + 0.5 * sin(2.0 * PI * tSec / SKY_BREATH_PERIOD_SEC)

/** The haze gain `bH` of the sky shader: 0.6 at low tide, 1.4 at high tide. */
internal fun skyHazeGain(breath: Double): Double = 0.6 + 0.8 * breath

internal fun skyShaderTime(tSec: Double): Double = tSec.mod(SKY_SHADER_TIME_WRAP)

/** The one horizon haze colour: the sea rim, the tentacle haze and the Ygann fog all mix toward it. */
class SkyHaze {
    var r = 0f
        private set
    var g = 0f
        private set
    var b = 0f
        private set

    init {
        update(0.5)
    }

    fun update(breath: Double) {
        val gain = skyHazeGain(breath)
        r = ((20.0 + 14.0 * gain) / 255.0).toFloat()
        g = ((15.0 + 10.0 * gain) / 255.0).toFloat()
        b = ((28.0 + 20.0 * gain) / 255.0).toFloat()
    }
}
