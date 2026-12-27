package org.shipwrights.enderkinesis.client.volume

import com.mojang.logging.LogUtils
import java.util.function.IntSupplier
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.EffectInstance

/** A full-screen volume program, with `DepthSampler` bound to [VolumeDepth]. Render thread only. */
class VolumeEffect(private val name: String, private vararg val samplers: Pair<String, IntSupplier>) {
    private var effect: EffectInstance? = null

    // A program that does not compile fails again on each attempt, so try one time only until the next resource reload.
    private var loadFailed = false

    private val madeDepth: IntSupplier = samplers.firstOrNull { it.first == "DepthSampler" }?.second ?: SCENE_DEPTH
    private var otherDepth = 0
    private val otherDepthSupplier = IntSupplier { otherDepth }

    init {
        RenderThreadEffects.all += this
    }

    /** The loaded program, or null when it did not compile. */
    fun get(): EffectInstance? {
        effect?.let { return it }
        if (loadFailed) return null
        val loaded = load()
        if (loaded == null) loadFailed = true else effect = loaded
        return loaded
    }

    /** Points `DepthSampler` at [textureId] until [useSceneDepth], for a pass over a target that is not main. */
    fun useDepth(textureId: Int) {
        otherDepth = textureId
        effect?.setSampler("DepthSampler", otherDepthSupplier)
    }

    /** Points `DepthSampler` back at the texture this program was made with. */
    fun useSceneDepth() {
        effect?.setSampler("DepthSampler", madeDepth)
    }

    /** Frees the program; the next [get] loads it again from the current resources. */
    fun close() {
        effect?.close()
        effect = null
        loadFailed = false
    }

    // Samplers a program does not declare are ignored, so passes can share one sampler set.
    private fun load(): EffectInstance? = try {
        EffectInstance(IncludingResourceManager(Minecraft.getInstance().resourceManager), name).also {
            it.setSampler("DepthSampler", SCENE_DEPTH)
            for ((sampler, texture) in samplers) it.setSampler(sampler, texture)
        }
    } catch (t: Throwable) {
        LOG.warn("Failed to load volume shader program {}", name, t)
        null
    }

    private companion object {
        val LOG = LogUtils.getLogger()
        val SCENE_DEPTH = IntSupplier { VolumeDepth.textureId(Minecraft.getInstance().mainRenderTarget) }
    }
}

// Render thread only: owners create their programs there and the client reload listener runs there.
private object RenderThreadEffects {
    val all = ArrayList<VolumeEffect>()
}

/** Closes every volume program after a resource reload, so a pack change or a fixed shader takes effect. */
fun closeVolumeEffects() {
    for (effect in RenderThreadEffects.all) effect.close()
}
