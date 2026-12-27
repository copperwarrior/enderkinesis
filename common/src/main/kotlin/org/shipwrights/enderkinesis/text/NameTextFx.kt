package org.shipwrights.enderkinesis.text

import java.util.Optional
import kotlin.math.floor
import kotlin.math.sin
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.FormattedText
import net.minecraft.network.chat.Style
import net.minecraft.util.Mth

/*
 * Animated name effects (rainbow, wavy) carried in a Style's insertion, so they stay on a name tag, on the entity it
 * names, and through a Name Eater's eat and restore. The server only stores the marker; the client font draws it.
 * Entity.getDisplayName replaces the ROOT insertion with the UUID, so the marker must sit on a child of an empty root.
 */

const val NAME_FX_RAINBOW = 1
const val NAME_FX_WAVY = 2

private const val PREFIX = "enderkinesis:fx:"
private const val RAINBOW_CODE = 'r'
private const val WAVY_CODE = 'w'

private const val HUE_PER_MS = 0.0004
private const val HUE_PER_GLYPH = 0.08
private const val WAVE_PIXELS = 1.0
private const val WAVE_RAD_PER_MS = 0.006
private const val WAVE_RAD_PER_GLYPH = 0.7

/** The insertion that marks [flags], or null for none. */
fun nameFxInsertion(flags: Int): String? {
    if (flags == 0) return null
    val out = StringBuilder(PREFIX)
    if (flags and NAME_FX_RAINBOW != 0) out.append(RAINBOW_CODE)
    if (flags and NAME_FX_WAVY != 0) out.append(WAVY_CODE)
    return out.toString()
}

/** The effect flags in an insertion; 0 when it is not ours. Allocation-free: the font calls it for each glyph. */
fun nameFxFlags(insertion: String?): Int {
    if (insertion == null || !insertion.startsWith(PREFIX)) return 0
    var flags = 0
    for (i in PREFIX.length until insertion.length) {
        when (insertion[i]) {
            RAINBOW_CODE -> flags = flags or NAME_FX_RAINBOW
            WAVY_CODE -> flags = flags or NAME_FX_WAVY
        }
    }
    return flags
}

/** The style of the first part of [name] that carries a name effect marker, parent styles merged in; null for none. */
fun nameFxStyle(name: Component): Style? = name.visit(
    FormattedText.StyledContentConsumer<Style> { style, _ ->
        if (nameFxFlags(style.insertion) != 0) Optional.of(style) else Optional.empty()
    },
    Style.EMPTY,
).orElse(null)

/** [text] as a name in [style], on a child of an empty root so the marker outlives Entity.getDisplayName. */
fun nameFxComponent(text: String, style: Style): Component = Component.empty().append(Component.literal(text).withStyle(style))

/** RGB of glyph [index] of a rainbow name at [millis]: the hue runs along the name and through time. */
fun nameFxRainbowRgb(index: Int, millis: Long): Int {
    val hue = (millis * HUE_PER_MS + index * HUE_PER_GLYPH) % 1.0
    return nameFxHueRgb(hue.toFloat())
}

/** Pixels glyph [index] of a wavy name moves up or down at [millis]. */
fun nameFxWaveDy(index: Int, millis: Long): Float = (WAVE_PIXELS * sin(millis * WAVE_RAD_PER_MS + index * WAVE_RAD_PER_GLYPH)).toFloat()

/** Full saturation and value; [hue] wraps into [0, 1). */
internal fun nameFxHueRgb(hue: Float): Int {
    val h = hue - floor(hue)
    // Mth.hsvToRgb reads a hue of exactly 1 as sector 0 with f = 6, which is not red.
    return Mth.hsvToRgb(if (h >= 1f) 0f else h, 1f, 1f)
}
