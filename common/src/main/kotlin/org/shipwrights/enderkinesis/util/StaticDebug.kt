package org.shipwrights.enderkinesis.util

import com.mojang.logging.LogUtils
import net.minecraft.world.level.Level

// STATIC-DEBUG: strip
const val STATIC_DEBUG = true

private val STATIC_LOG = LogUtils.getLogger()

// STATIC-DEBUG: strip
fun staticDebug(who: String, id: Long, value: Boolean?, level: Level?, claim: String?) {
    if (!STATIC_DEBUG) return
    STATIC_LOG.info("[STATIC-DEBUG] {} id={} static={} dim={} claim={}", who, id, value, level?.dimension()?.location(), claim)
}

// STATIC-DEBUG: strip
fun staticDebugNote(msg: String) {
    if (!STATIC_DEBUG) return
    STATIC_LOG.info("[STATIC-DEBUG] {}", msg)
}
