package org.shipwrights.enderkinesis.client.profile.bench

import com.mojang.blaze3d.platform.NativeImage
import java.io.File
import java.io.IOException
import net.minecraft.Util
import net.minecraft.client.Minecraft
import net.minecraft.client.Screenshot
import org.shipwrights.enderkinesis.client.volume.volumeFullRes

/** The bench's world render size, apart from the window, and its per-scene screenshots. Render thread only. */
internal class BenchCapture {
    val width: Int
    val height: Int
    private val tag: String
    private var resizeQueued = false

    init {
        val size = System.getProperty("enderkinesis.benchSize", "").ifEmpty { DEFAULT_SIZE }
        val parts = SIZE.matchEntire(size)
        requireNotNull(parts) { "enderkinesis.benchSize must be WIDTHxHEIGHT, for example 2560x1440, not '$size'" }
        width = parts.groupValues[1].toInt()
        height = parts.groupValues[2].toInt()
        require(width in 1..MAX_SIDE && height in 1..MAX_SIDE) { "enderkinesis.benchSize sides must be 1..$MAX_SIDE, not $size" }
        val res = if (volumeFullRes) "full" else "half"
        tag = System.getProperty("enderkinesis.benchTag", "").ifEmpty { "$res-${width}x$height" }.replace(UNSAFE, "-")
    }

    /**
     * True when the main target is at the bench size. Vanilla's huge-screenshot path uses the same Window.setWidth
     * and resizeDisplay; a real framebuffer resize from GLFW puts the window size back, so each frame checks it.
     */
    fun holdSize(mc: Minecraft): Boolean {
        val window = mc.window
        if (window.width == width && window.height == height && mc.mainRenderTarget.width == width) return true
        if (!resizeQueued) {
            resizeQueued = true
            // Between frames: a resize inside GameRenderer.render would drop the bound main target for that frame.
            mc.tell {
                resizeQueued = false
                window.width = width
                window.height = height
                mc.resizeDisplay()
            }
        }
        return false
    }

    /** One PNG of the main target. */
    fun screenshot(mc: Minecraft, scene: String) = save(mc, Screenshot.takeScreenshot(mc.mainRenderTarget), scene)

    /** Writes [image] as <scene>.png on the IO pool and closes it. It fails with no log line, as the user asked. */
    fun save(mc: Minecraft, image: NativeImage, scene: String) {
        val dir = File(mc.gameDirectory, "screenshots/bench/$tag")
        Util.ioPool().execute {
            image.use {
                try {
                    dir.mkdirs()
                    it.writeToFile(File(dir, scene.replace(UNSAFE, "-") + ".png"))
                } catch (ignored: IOException) {
                    // The bench measures without log lines; a missing screenshot shows by its absence.
                }
            }
        }
    }

    private companion object {
        const val DEFAULT_SIZE = "1920x1080"
        const val MAX_SIDE = 8192
        val SIZE = Regex("""(\d+)x(\d+)""")
        val UNSAFE = Regex("""[^A-Za-z0-9._-]""")
    }
}
