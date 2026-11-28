package org.shipwrights.enderkinesis.entity

import net.minecraft.tags.DamageTypeTags
import net.minecraft.world.damagesource.DamageSource
import net.minecraft.world.entity.player.Player

/**
 * The Ender Dragon's hit rule (1.20.1 EnderDragon.hurt(EnderDragonPart, DamageSource, float)): a hit counts only when a
 * player caused it or its type is in #always_hurts_ender_dragons (the explosions). The kill types also count, unlike
 * the dragon, which overrides kill() instead; else /kill and the void could not remove a drake.
 */
internal fun hurtsLikeDragon(fromPlayer: Boolean, alwaysHurtsDragons: Boolean, bypassesInvulnerability: Boolean): Boolean =
    fromPlayer || alwaysHurtsDragons || bypassesInvulnerability

internal fun DamageSource.hurtsLikeDragon(): Boolean = hurtsLikeDragon(
    entity is Player, `is`(DamageTypeTags.ALWAYS_HURTS_ENDER_DRAGONS), `is`(DamageTypeTags.BYPASSES_INVULNERABILITY),
)
