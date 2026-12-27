package org.shipwrights.enderkinesis.dimension

import net.minecraft.resources.ResourceLocation
import org.shipwrights.enderkinesis.EnderkinesisMod
import java.util.Locale

/** One Ygann Madness moment that `/enderkinesis madness` can start alone. */
enum class YgannMadnessEvent(val side: Side) {
    TELEPORT(Side.SERVER),
    HOTBAR_SWAP(Side.SERVER),
    STAGGER(Side.SERVER),
    FOOTSTEPS(Side.SERVER),
    WATER_DAMAGE(Side.SERVER),
    PASSIVE_DAMAGE(Side.SERVER),
    ENDERMAN_AGGRO(Side.SERVER),
    DEATH_ENDERMAN(Side.SERVER),
    SONG(Side.CLIENT),
    LAUGH(Side.CLIENT),
    WRONG_THUNDER(Side.CLIENT),
    DOOR_POUNDING(Side.CLIENT),
    HEAD_TWITCH(Side.SIGN),
    STARE(Side.SIGN),
    SWAY(Side.SIGN),
    ARM_TWITCH(Side.SIGN),
    SHADOW_FADE(Side.SIGN),
    ;

    val id: String = name.lowercase(Locale.ROOT)

    /** SERVER runs on the server; CLIENT runs on the target's client; SIGN runs on every client that sees the target. */
    enum class Side { SERVER, CLIENT, SIGN }

    companion object {
        /** S2C: event ordinal (varInt), amplifier (byte), target UUID. */
        val TRIGGER: ResourceLocation = EnderkinesisMod.id("ygann_madness/trigger")
    }
}
