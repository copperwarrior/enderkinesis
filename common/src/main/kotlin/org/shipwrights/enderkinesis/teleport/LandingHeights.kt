package org.shipwrights.enderkinesis.teleport

/**
 * Base Y values to test for a ship landing, nearest to [sourceY] first: the source height clamped
 * into [lo]..[hi], then up and down by [stride] in turn (up first at equal distance).
 * At most [maxSteps] values; empty when the band is empty.
 */
fun landingBaseYs(sourceY: Int, lo: Int, hi: Int, stride: Int, maxSteps: Int): IntArray {
    require(stride > 0) { "stride must be positive: $stride" }
    require(maxSteps > 0) { "maxSteps must be positive: $maxSteps" }
    if (hi < lo) return IntArray(0)
    val start = sourceY.coerceIn(lo, hi)
    val out = IntArray(maxSteps)
    out[0] = start
    var count = 1
    var k = 1
    while (count < maxSteps) {
        val up = start + k * stride
        val down = start - k * stride
        if (up > hi && down < lo) break
        if (up <= hi) out[count++] = up
        if (down >= lo && count < maxSteps) out[count++] = down
        k++
    }
    return out.copyOf(count)
}
