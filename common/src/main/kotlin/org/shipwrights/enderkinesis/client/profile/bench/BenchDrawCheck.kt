package org.shipwrights.enderkinesis.client.profile.bench

import com.mojang.blaze3d.platform.NativeImage
import kotlin.math.abs
import net.minecraft.client.Minecraft
import net.minecraft.client.Screenshot

/**
 * Compares the frame with a scene's volume shown against the frame with it hidden. A pass that runs but changes no
 * pixel (for example light whose alpha the composite discards) then fails the scene instead of timing an empty pass.
 * Render thread only, at frame end, outside the measured frames.
 */
internal class BenchDrawCheck {
    private var shown: NativeImage? = null

    fun grabShown(mc: Minecraft) {
        shown?.close()
        shown = Screenshot.takeScreenshot(mc.mainRenderTarget)
    }

    /**
     * True when enough pixels of this hidden frame differ from the shown one: a share of the whole image, or a pixel
     * count inside [region] (left, top, right, bottom in pixels) when the scene gives one. A count, not a share: the
     * box of a small volume is mostly not the volume. On a fail, [onFail] gets both images, with the region drawn on
     * them, and must close them.
     */
    fun drew(mc: Minecraft, region: IntArray?, onFail: (shown: NativeImage, hidden: NativeImage) -> Unit): Boolean {
        val a = shown ?: return false
        shown = null
        val b = Screenshot.takeScreenshot(mc.mainRenderTarget)
        val pass = a.width == b.width && a.height == b.height && enoughChanged(a, b, region)
        if (pass) {
            a.close()
            b.close()
        } else {
            if (region != null) {
                outline(a, region)
                outline(b, region)
            }
            onFail(a, b)
        }
        return pass
    }

    fun discard() {
        shown?.close()
        shown = null
    }

    private fun enoughChanged(a: NativeImage, b: NativeImage, region: IntArray?): Boolean {
        val step = if (region == null) STEP else 1
        val x0 = region?.get(0)?.coerceIn(0, a.width) ?: 0
        val y0 = region?.get(1)?.coerceIn(0, a.height) ?: 0
        val x1 = region?.get(2)?.coerceIn(0, a.width) ?: a.width
        val y1 = region?.get(3)?.coerceIn(0, a.height) ?: a.height
        var samples = 0
        var changed = 0
        for (y in y0 until y1 step step) {
            for (x in x0 until x1 step step) {
                samples++
                if (differs(a.getPixelRGBA(x, y), b.getPixelRGBA(x, y))) changed++
            }
        }
        if (samples == 0) return false
        if (region == null) return changed.toDouble() / samples >= MIN_CHANGED_SHARE
        // Scaled from 1080 rows, so the bench size does not move the bar.
        val scale = a.height.toDouble() / REFERENCE_ROWS
        return changed >= MIN_REGION_PIXELS * scale * scale
    }

    private fun outline(image: NativeImage, region: IntArray) {
        val x0 = region[0].coerceIn(0, image.width - 1)
        val y0 = region[1].coerceIn(0, image.height - 1)
        val x1 = region[2].coerceIn(0, image.width - 1)
        val y1 = region[3].coerceIn(0, image.height - 1)
        for (x in x0..x1) {
            image.setPixelRGBA(x, y0, OUTLINE)
            image.setPixelRGBA(x, y1, OUTLINE)
        }
        for (y in y0..y1) {
            image.setPixelRGBA(x0, y, OUTLINE)
            image.setPixelRGBA(x1, y, OUTLINE)
        }
    }

    // RGB bytes only; alpha in the main target is not what the screen shows.
    private fun differs(p: Int, q: Int): Boolean =
        channel(p, q, 0) > MIN_STEP || channel(p, q, 8) > MIN_STEP || channel(p, q, 16) > MIN_STEP

    private fun channel(p: Int, q: Int, shift: Int) = abs(((p ushr shift) and 0xFF) - ((q ushr shift) and 0xFF))

    private companion object {
        const val STEP = 4
        // Over the dither (±1) and particle flicker; a faint glow still moves a channel this much.
        const val MIN_STEP = 6
        // 0.25 % of the whole image: frost motes alone change about 0.1 %.
        const val MIN_CHANGED_SHARE = 0.0025
        // At 1080 rows: the willfaer flame at 6 blocks changes about 1200 pixels; a hidden flame leaves only dither.
        const val MIN_REGION_PIXELS = 300.0
        const val REFERENCE_ROWS = 1080.0
        // Opaque magenta, as NativeImage packs it (ABGR).
        const val OUTLINE = 0xFFFF00FF.toInt()
    }
}
