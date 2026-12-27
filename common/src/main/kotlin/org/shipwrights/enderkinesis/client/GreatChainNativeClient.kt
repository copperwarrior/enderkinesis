package org.shipwrights.enderkinesis.client

import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.VertexConsumer
import com.mojang.logging.LogUtils
import dev.architectury.networking.NetworkManager
import net.minecraft.client.Camera
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.client.resources.model.BakedModel
import net.minecraft.util.Mth
import net.minecraft.world.phys.Vec3
import org.joml.Quaterniond
import org.joml.Quaternionf
import org.joml.Vector3d
import org.shipwrights.enderkinesis.body.GREAT_CHAIN_LINK
import org.shipwrights.enderkinesis.body.GreatChainNative
import org.shipwrights.enderkinesis.body.GreatChainNetwork
import org.shipwrights.enderkinesis.body.GreatChainAnchorRef
import org.shipwrights.enderkinesis.body.GreatChainLinkMeasure
import org.shipwrights.enderkinesis.body.LocalStaple
import org.shipwrights.enderkinesis.body.NO_SHIP
import org.shipwrights.enderkinesis.body.localStaple
import org.shipwrights.enderkinesis.body.NativeChainEnd
import org.shipwrights.enderkinesis.body.NativeChainRef
import org.shipwrights.enderkinesis.body.NativeLinkPoses
import org.shipwrights.enderkinesis.body.NATIVE_MAX_LINKS
import org.shipwrights.enderkinesis.body.nativeKeyChain
import org.shipwrights.enderkinesis.body.nativeKeyIndex
import org.shipwrights.enderkinesis.body.nativeLinkKey
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.chains.ChainId
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.shipObjectWorld

/** One native test chain on the client. Client thread only. */
class ClientNativeChain(
    override val chainId: ChainId,
    override val anchorA: GreatChainAnchorRef?,
    override val anchorB: GreatChainAnchorRef?,
) : NativeChainRef {
    /** Each staple in its anchor's frame, read once its block is here. */
    var stapleA: LocalStaple? = null
    var stapleB: LocalStaple? = null

    /** Kept from frame to frame: the frames and twist carry on until a cut or reload makes a new entry. */
    val poses = NativeLinkPoses(GreatChainLinkMeasure.maxPitch, GreatChainLinkMeasure.minPitch)
    var nodes = DoubleArray(0)

    // The update-rate check: snapshot changes seen in the first WATCH_TICKS client ticks.
    var lastPhysicsTick = Long.MIN_VALUE
    var updates = 0
    var watched = 0

    /** This frame's light of each drawn link, for the bright pass; [drawn] is false when the chain had no nodes. */
    var lights = IntArray(0)
    var drawn = false
}

/** Client mirror of the native test chains: draws their links and logs the update rate once. */
@OptIn(GameTickOnly::class, VsBeta::class)
object GreatChainNativeClient {
    private val LOG = LogUtils.getLogger()
    private const val MAX_DISTANCE_SQR = 128.0 * 128.0
    private const val WATCH_TICKS = 200

    // Client thread only.
    val entries = ArrayList<ClientNativeChain>()
    private val q = Quaterniond()
    private val qf = Quaternionf()
    private val endA = NativeChainEnd()
    private val endB = NativeChainEnd()
    private val at = Vector3d()
    private var lastFrameNanos = 0L

    fun hasAny(): Boolean = entries.isNotEmpty()

    fun init() {
        NetworkManager.registerReceiver(NetworkManager.Side.S2C, GreatChainNetwork.NATIVE_LIST) { buf, _ ->
            val n = buf.readVarInt()
            val list = ArrayList<ClientNativeChain>(n)
            repeat(n) {
                val id = buf.readLong()
                val a = GreatChainNative.readAnchor(buf)
                val b = GreatChainNative.readAnchor(buf)
                list.add(ClientNativeChain(ChainId(id), a, b))
            }
            Minecraft.getInstance().execute {
                // A chain that stays keeps its entry, so its links keep their frames and twist.
                for (i in list.indices) {
                    val fresh = list[i]
                    val old = entries.firstOrNull { it.chainId == fresh.chainId && it.anchorA == fresh.anchorA && it.anchorB == fresh.anchorB }
                    if (old != null) list[i] = old
                }
                entries.clear()
                entries.addAll(list)
            }
        }
        onClientPostTick { mc -> tick(mc) }
    }

    fun copyNodes(chainId: ChainId, out: DoubleArray, alpha: Double): Int =
        Minecraft.getInstance().level?.shipObjectWorld?.allChains?.getById(chainId)?.copyInterpolatedNodePositions(alpha, out) ?: 0

    private fun tick(mc: Minecraft) {
        val level = mc.level ?: return
        for (i in entries.indices) {
            val e = entries[i]
            if (e.watched > WATCH_TICKS) continue
            val tick = level.shipObjectWorld.allChains.getById(e.chainId)?.status?.physicsTick ?: continue
            if (tick != e.lastPhysicsTick) {
                e.lastPhysicsTick = tick
                e.updates++
            }
            if (++e.watched == WATCH_TICKS) {
                LOG.info("[native chain] {} client updates: {} in {} ticks (~{} Hz)", e.chainId.value, e.updates, WATCH_TICKS, e.updates * 20 / WATCH_TICKS)
            }
        }
    }

    /**
     * Steps [e]'s poses by [dt] on its nodes at [alpha] between the last two snapshots; false when the chain has no nodes
     * here. The rigid ends use their render pose, so the pinned end links sit on the drawn rigid links.
     */
    private fun update(level: ClientLevel, e: ClientNativeChain, alpha: Double, dt: Double): Boolean {
        var n = copyNodes(e.chainId, e.nodes, alpha)
        if (n * 3 > e.nodes.size) {
            e.nodes = DoubleArray(n * 3)
            n = copyNodes(e.chainId, e.nodes, alpha)
        }
        if (n <= 0) return false
        if (e.stapleA == null) e.stapleA = e.anchorA?.let { level.localStaple(it) }
        if (e.stapleB == null) e.stapleB = e.anchorB?.let { level.localStaple(it) }
        setEnd(level, e.anchorA, e.stapleA, endA)
        setEnd(level, e.anchorB, e.stapleB, endB)
        e.poses.update(e.nodes, n, endA, endB, dt)
        return true
    }

    /** A ship anchor's staple uses the ship's render pose, so the end links sit on the drawn staple. */
    private fun setEnd(level: ClientLevel, ref: GreatChainAnchorRef?, local: LocalStaple?, end: NativeChainEnd) {
        end.clear()
        if (ref == null || local == null) return
        if (ref.shipId == NO_SHIP) {
            end.setStaple(local, null, null)
            return
        }
        val t = level.shipObjectWorld.allShips.getById(ref.shipId)?.renderTransform ?: return
        end.setStaple(local, t.shipToWorld, t.shipToWorldRotation)
    }

    /** True when a link that the last [render] drew is powered. */
    var drewPowered = false
        private set

    /** Steps and draws the base links; the count of links drawn. */
    fun render(poseStack: PoseStack, camera: Camera, consumer: VertexConsumer, model: BakedModel, level: ClientLevel): Int {
        drewPowered = false
        if (entries.isEmpty()) return 0
        val alpha = Mth.clamp(Minecraft.getInstance().frameTime.toDouble(), 0.0, 1.0)
        // The twist runs at the frame rate; the pose step clamps a long frame.
        val now = System.nanoTime()
        val dt = if (lastFrameNanos == 0L) 0.0 else (now - lastFrameNanos) / 1.0e9
        lastFrameNanos = now
        val cam = camera.position
        var powered = false
        var drawn = 0
        for (k in entries.indices) {
            val e = entries[k]
            e.drawn = update(level, e, alpha, dt)
            if (!e.drawn) continue
            val poses = e.poses
            if (e.lights.size < poses.count) e.lights = IntArray(poses.count)
            for (i in 0 until poses.count) {
                if (!pose(poseStack, cam, poses, i)) continue
                val power = powerOf(e, i)
                e.lights[i] = GreatChainRenderer.drawBase(poseStack, consumer, model, level, at.set(poses.centreX(i), poses.centreY(i), poses.centreZ(i)))
                poseStack.popPose()
                powered = powered || power > 0
                drawn++
            }
        }
        drewPowered = powered
        return drawn
    }

    /** The bright copies over the powered links that [render] drew this frame. */
    fun renderBright(poseStack: PoseStack, camera: Camera, fade: AlphaVertexConsumer, bright: BakedModel) {
        val cam = camera.position
        for (k in entries.indices) {
            val e = entries[k]
            if (!e.drawn) continue
            for (i in 0 until e.poses.count) {
                val power = powerOf(e, i)
                if (power <= 0 || !pose(poseStack, cam, e.poses, i)) continue
                GreatChainRenderer.drawBright(poseStack, fade, bright, power, e.lights[i])
                poseStack.popPose()
            }
        }
    }

    private fun powerOf(e: ClientNativeChain, link: Int): Int =
        if (link >= NATIVE_MAX_LINKS) 0 else GreatChainClient.power.get(nativeLinkKey(e.chainId.value, link)).toInt()

    /** Pushes the pose of link [i]; false (and no push) when it is too far. */
    private fun pose(poseStack: PoseStack, cam: Vec3, poses: NativeLinkPoses, i: Int): Boolean {
        val dx = poses.centreX(i) - cam.x
        val dy = poses.centreY(i) - cam.y
        val dz = poses.centreZ(i) - cam.z
        if (dx * dx + dy * dy + dz * dz > MAX_DISTANCE_SQR) return false
        poses.rotation(i, q)
        val c = GREAT_CHAIN_LINK.modelCentre
        poseStack.pushPose()
        poseStack.translate(dx, dy, dz)
        poseStack.mulPose(qf.set(q.x.toFloat(), q.y.toFloat(), q.z.toFloat(), q.w.toFloat()))
        poseStack.translate(-c.x(), -c.y(), -c.z())
        return true
    }

    /** Sets [out] to the centre of the link that [key] names, from the last drawn poses; false when it is not drawn. */
    fun linkCentre(key: Long, out: Vector3d): Boolean {
        val chain = nativeKeyChain(key)
        val index = nativeKeyIndex(key)
        for (k in entries.indices) {
            val e = entries[k]
            if (e.chainId.value != chain) continue
            if (!e.drawn || index >= e.poses.count) return false
            out.set(e.poses.centreX(index), e.poses.centreY(index), e.poses.centreZ(index))
            return true
        }
        return false
    }

    /** Pushes the last drawn pose of the link that [key] names; false (and no push) when it is not drawn or too far. */
    fun pushPose(poseStack: PoseStack, cam: Vec3, key: Long): Boolean {
        val chain = nativeKeyChain(key)
        val index = nativeKeyIndex(key)
        for (k in entries.indices) {
            val e = entries[k]
            if (e.chainId.value != chain) continue
            return e.drawn && index < e.poses.count && pose(poseStack, cam, e.poses, index)
        }
        return false
    }
}
