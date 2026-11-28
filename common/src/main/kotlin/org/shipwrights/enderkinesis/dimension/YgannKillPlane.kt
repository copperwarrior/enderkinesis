package org.shipwrights.enderkinesis.dimension

import net.minecraft.server.level.ServerLevel

/** Same depth as vanilla's out-of-world kill (minBuildHeight - 64), so a frozen mob and its body leave together. */
const val YGANN_KILL_MARGIN = 64

/** The kill height for a world with [minBuildHeight]. */
fun killPlaneY(minBuildHeight: Int): Double = (minBuildHeight - YGANN_KILL_MARGIN).toDouble()

/** True when a body at height [y] is below the kill plane [killY]. NaN never counts. */
fun isBelowKillPlane(y: Double, killY: Double): Boolean = y < killY

/** Our standalone bodies leave the game below this height; only Ygann has one, every other level gives -infinity. */
fun ServerLevel.bodyKillY(): Double =
    if (dimension() == YgannAbyss.LEVEL_KEY) killPlaneY(minBuildHeight) else Double.NEGATIVE_INFINITY
