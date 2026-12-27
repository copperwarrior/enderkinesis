package org.shipwrights.enderkinesis.client.profile

import dev.architectury.event.events.client.ClientLifecycleEvent
import java.nio.ByteBuffer
import java.nio.IntBuffer
import org.lwjgl.BufferUtils
import org.lwjgl.system.MemoryStack
import org.lwjgl.util.remotery.Remotery
import org.lwjgl.util.remotery.RemoteryGL

// lwjgl-remotery is on the dev runtime only: with the property off, no code path loads a Remotery class.
private val gpuProfileOn: Boolean = java.lang.Boolean.getBoolean("enderkinesis.gpuProfile")

private val remotery = lazy(LazyThreadSafetyMode.NONE) { RemoterySession() }

/** A named Remotery GPU sample. Zones nest. Render thread only. */
class GpuZone(name: String) {
    private val key = if (gpuProfileOn) ZoneKey(name) else null

    fun begin() {
        key?.let { remotery.value.beginGpu(it) }
    }

    fun end() {
        if (key != null) remotery.value.endGpu()
    }
}

/** A named Remotery CPU sample. Zones nest. Render thread only. */
class CpuZone(name: String) {
    private val key = if (gpuProfileOn) ZoneKey(name) else null

    fun begin() {
        key?.let { remotery.value.beginCpu(it) }
    }

    fun end() {
        if (key != null) remotery.value.endCpu()
    }
}

fun initGpuProfile() {
    if (!gpuProfileOn) return
    ClientLifecycleEvent.CLIENT_STOPPING.register {
        if (remotery.isInitialized()) remotery.value.close()
    }
}

private class ZoneKey(name: String) {
    val name: ByteBuffer = name.toByteArray(Charsets.UTF_8).let { utf8 ->
        BufferUtils.createByteBuffer(utf8.size + 1).put(utf8).put(0).flip()
    }
    val hashCache: IntBuffer = BufferUtils.createIntBuffer(1)
}

// Made on the first begin, so the GL context exists for rmt_BindOpenGL.
private class RemoterySession {
    private val instance: Long

    init {
        MemoryStack.stackPush().use { stack ->
            Remotery.rmt_Settings()?.let { settings ->
                settings.limit_connections_to_localhost(true)
                // The defaults queue and send fewer samples than a busy frame makes: samples drop, and the backlog is lost at quit.
                settings.messageQueueSizeInBytes(MESSAGE_QUEUE_BYTES)
                settings.maxNbMessagesPerUpdate(MESSAGES_PER_UPDATE)
            }
            val out = stack.mallocPointer(1)
            val error = Remotery.rmt_CreateGlobalInstance(out)
            check(error == Remotery.RMT_ERROR_NONE) { "Remotery did not start: error $error" }
            instance = out.get(0)
        }
        RemoteryGL.rmt_BindOpenGL()
    }

    fun beginGpu(key: ZoneKey) = RemoteryGL.rmt_BeginOpenGLSample(key.name, key.hashCache)

    fun endGpu() = RemoteryGL.rmt_EndOpenGLSample()

    fun beginCpu(key: ZoneKey) = Remotery.rmt_BeginCPUSample(key.name, Remotery.RMTSF_None, key.hashCache)

    fun endCpu() = Remotery.rmt_EndCPUSample()

    fun close() {
        RemoteryGL.rmt_UnbindOpenGL()
        Remotery.rmt_DestroyGlobalInstance(instance)
    }
}

private const val MESSAGE_QUEUE_BYTES = 64 * 1024 * 1024
private const val MESSAGES_PER_UPDATE = 4096
