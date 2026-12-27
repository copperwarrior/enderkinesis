package org.shipwrights.enderkinesis.client.profile.bench

/** GameRendererVolumeBenchMixin adds this to GameRenderer, so the other bench mixins reach its one bench. */
interface VolumeBenchHolder {
    fun enderkinesisVolumeBench(): VolumeBench
}
