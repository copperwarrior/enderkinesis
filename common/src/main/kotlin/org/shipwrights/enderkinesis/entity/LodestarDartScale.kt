package org.shipwrights.enderkinesis.entity

private const val BASE_EXPLOSION_RADIUS = 1.5f

/** The radius of TNT. A dart from an enlarged ship stays below a larger blast. */
private const val MAX_EXPLOSION_RADIUS = 4.0f

/** The volume of a vanilla explosion: 64 blocks of range. */
private const val BASE_BURST_VOLUME = 4.0f

/** N·s for each shot: approximately 1 m/s on a 2 t skiff. */
private const val BASE_RECOIL_IMPULSE = 2000.0

private const val BASE_DROP_SPACING = 0.4

/** The trail buffer holds a full trail at this spacing, also at a very high frame rate. */
private const val MIN_DROP_SPACING = 0.1

internal fun lodestarDartScale(shipScale: Double): Float {
    val scale = shipScale.toFloat()
    return if (scale.isFinite() && scale > 0f) scale else 1f
}

internal fun dartExplosionRadius(scale: Float): Float = (BASE_EXPLOSION_RADIUS * scale).coerceAtMost(MAX_EXPLOSION_RADIUS)

/** The burst shows the blast, so it stops at the same cap. */
internal fun dartBurstScale(scale: Float): Float = dartExplosionRadius(scale) / BASE_EXPLOSION_RADIUS

internal fun dartBurstVolume(scale: Float): Float = BASE_BURST_VOLUME * scale.coerceAtMost(1f)

/** VS2 multiplies ship mass by scale³, so the same power gives the same change of speed. */
internal fun dartRecoilImpulse(scale: Float): Double = BASE_RECOIL_IMPULSE * scale * scale * scale

internal fun dartTrailSpacing(scale: Float): Double = (BASE_DROP_SPACING * scale).coerceAtLeast(MIN_DROP_SPACING)
