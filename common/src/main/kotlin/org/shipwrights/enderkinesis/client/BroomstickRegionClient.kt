package org.shipwrights.enderkinesis.client

import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.VertexConsumer
import dev.architectury.event.events.client.ClientPlayerEvent
import dev.architectury.event.events.client.ClientTickEvent
import dev.architectury.networking.NetworkManager
import net.minecraft.Util
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.client.renderer.MultiBufferSource
import net.minecraft.client.renderer.RenderType
import net.minecraft.core.BlockPos
import net.minecraft.util.Mth
import org.joml.Matrix3f
import org.joml.Matrix4f
import org.joml.Vector3d
import org.shipwrights.enderkinesis.broomstick.BroomstickCircles
import org.shipwrights.enderkinesis.broomstick.BroomstickClientIds
import org.shipwrights.enderkinesis.broomstick.BroomstickRelease
import org.shipwrights.enderkinesis.broomstick.BroomstickSeat
import org.shipwrights.enderkinesis.broomstick.BroomstickShips
import org.valkyrienskies.core.api.ships.ClientShip
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.getShipManagingPos
import org.valkyrienskies.mod.common.shipObjectWorld
import org.valkyrienskies.mod.common.util.IEntityDraggingInformationProvider

/** The build region over a lit Ritual of the Broomstick circle: a glowing teal disc. Render thread only. */
object BroomstickRegionClient {

    private class Region(val center: BlockPos, val length: Float, val width: Float)

    private const val PULSE_PERIOD_MS = 2400L
    private const val FILL_ALPHA_MIN = 0.05f
    private const val FILL_ALPHA_MAX = 0.14f
    private const val LINE_ALPHA = 0.85f
    private const val TEAL_R = 0.25f
    private const val TEAL_G = 0.78f
    private const val TEAL_B = 0.72f

    private const val SEGMENTS = 64
    private val COS = FloatArray(SEGMENTS + 1) { Mth.cos(it * Mth.TWO_PI / SEGMENTS) }
    private val SIN = FloatArray(SEGMENTS + 1) { Mth.sin(it * Mth.TWO_PI / SEGMENTS) }

    private val regions = ArrayList<Region>()
    private var regionsLevel: ClientLevel? = null

    private val shipPose = PoseStack()
    private val shipTurn = Matrix4f()
    private val shipNormal = Matrix3f()
    private val camLocal = Vector3d()

    fun init() {
        NetworkManager.registerReceiver(NetworkManager.Side.S2C, BroomstickCircles.S2C_SHOW) { buf, _ ->
            val center = buf.readBlockPos()
            val length = buf.readFloat()
            val width = buf.readFloat()
            Minecraft.getInstance().execute {
                regions.removeIf { it.center == center }
                regions.add(Region(center, length, width))
            }
        }
        NetworkManager.registerReceiver(NetworkManager.Side.S2C, BroomstickCircles.S2C_HIDE) { buf, _ ->
            val center = buf.readBlockPos()
            Minecraft.getInstance().execute { regions.removeIf { it.center == center } }
        }
        NetworkManager.registerReceiver(NetworkManager.Side.S2C, BroomstickShips.S2C_KNOWN) { buf, _ ->
            val ships = BroomstickClientIds.read(buf)
            Minecraft.getInstance().execute { BroomstickClientIds.add(ships) }
        }
        NetworkManager.registerReceiver(NetworkManager.Side.S2C, BroomstickRelease.S2C_RELEASE) { buf, _ ->
            val shipId = buf.readLong()
            val fromX = buf.readDouble()
            val fromY = buf.readDouble()
            val fromZ = buf.readDouble()
            // At once, off the main thread: a VS2 ship update may be handled before the queued task.
            BroomstickRelease.holdOnClient(shipId, fromX, fromY, fromZ)
            Minecraft.getInstance().execute { releaseLocalPlayer(shipId) }
        }
        onClientLevelPostTick(ClientTickEvent.ClientLevel { level -> tickHolds(level) })
        ClientPlayerEvent.CLIENT_PLAYER_QUIT.register { _ ->
            BroomstickClientIds.clear()
            BroomstickRelease.clearClient()
            BroomstickSeat.clearClient()
        }
    }

    @OptIn(GameTickOnly::class) // Client tick, on the client's game thread.
    private fun tickHolds(level: ClientLevel) {
        BroomstickRelease.tickClient { id -> level.shipObjectWorld.loadedShips.getById(id)?.transform?.positionInWorld }
    }

    // The client drags its own player; it must let go before the ship's teleport reaches it.
    private fun releaseLocalPlayer(shipId: Long) {
        val player = Minecraft.getInstance().player ?: return
        val info = (player as IEntityDraggingInformationProvider).draggingInformation
        if (info.lastShipStoodOn != shipId) return
        info.lastShipStoodOn = null
        info.addedMovementLastTick = Vector3d()
    }

    @Suppress("UNUSED_PARAMETER") // partialTick: same signature as the other after-translucent renderers.
    fun renderAll(poseStack: PoseStack, consumers: MultiBufferSource, camX: Double, camY: Double, camZ: Double, partialTick: Float) {
        val level = Minecraft.getInstance().level ?: return
        if (level !== regionsLevel) {
            regions.clear()
            regionsLevel = level
        }
        if (regions.isEmpty()) return
        val phase = (Util.getMillis() % PULSE_PERIOD_MS).toFloat() / PULSE_PERIOD_MS * Mth.TWO_PI
        val fillAlpha = Mth.lerp(0.5f + 0.5f * Mth.sin(phase), FILL_ALPHA_MIN, FILL_ALPHA_MAX)
        for (region in regions) {
            val pose = framePose(poseStack, level, region.center, camX, camY, camZ) ?: continue
            val cx = region.center.x + 0.5 - camLocal.x
            val cz = region.center.z + 0.5 - camLocal.z
            val y0 = (region.center.y + 1.0 - camLocal.y).toFloat()
            val y1 = y0 + region.width
            val radius = region.length / 2f
            disc(pose.last(), consumers.getBuffer(AegisRenderType.FACE_GLOW), cx, cz, y0, y1, radius, fillAlpha)
            rings(pose.last(), consumers.getBuffer(RenderType.lines()), cx, cz, y0, y1, radius)
        }
    }

    /**
     * The pose of the circle's frame, with the camera in that frame in [camLocal]. A circle on a ship draws through
     * the ship's render transform. Null while the ship of a shipyard circle is not loaded here.
     */
    @Suppress("LongParameterList") // Camera-relative doubles keep the lines exact far from the world origin.
    @OptIn(GameTickOnly::class) // The client's game thread is the render thread, where this runs.
    private fun framePose(poseStack: PoseStack, level: ClientLevel, center: BlockPos, camX: Double, camY: Double, camZ: Double): PoseStack? {
        camLocal.set(camX, camY, camZ)
        val ship = level.getShipManagingPos(center) as? ClientShip ?: return poseStack
        val transform = ship.renderTransform
        transform.worldToShip.transformPosition(camLocal)
        shipTurn.set(transform.shipToWorld).setTranslation(0f, 0f, 0f)
        val last = shipPose.last()
        last.pose().set(poseStack.last().pose()).mul(shipTurn)
        // RenderType.lines() widens each line along its normal, so the normal must turn with the ship.
        last.normal().set(poseStack.last().normal()).mul(shipNormal.set(shipTurn).normal())
        return shipPose
    }

    // The top, the bottom and the side wall. A fan triangle is a quad with its last corner twice.
    @Suppress("LongParameterList") // Camera-relative values stay separate to avoid allocation.
    private fun disc(pose: PoseStack.Pose, out: VertexConsumer, cx: Double, cz: Double, y0: Float, y1: Float, radius: Float, alpha: Float) {
        val m = pose.pose()
        val x = cx.toFloat()
        val z = cz.toFloat()
        for (i in 0 until SEGMENTS) {
            val ax = x + COS[i] * radius
            val az = z + SIN[i] * radius
            val bx = x + COS[i + 1] * radius
            val bz = z + SIN[i + 1] * radius
            corner(m, out, x, y1, z, alpha); corner(m, out, ax, y1, az, alpha); corner(m, out, bx, y1, bz, alpha); corner(m, out, bx, y1, bz, alpha)
            corner(m, out, x, y0, z, alpha); corner(m, out, bx, y0, bz, alpha); corner(m, out, ax, y0, az, alpha); corner(m, out, ax, y0, az, alpha)
            corner(m, out, ax, y0, az, alpha); corner(m, out, bx, y0, bz, alpha); corner(m, out, bx, y1, bz, alpha); corner(m, out, ax, y1, az, alpha)
        }
    }

    @Suppress("LongParameterList") // Camera-relative values stay separate to avoid allocation.
    private fun rings(pose: PoseStack.Pose, out: VertexConsumer, cx: Double, cz: Double, y0: Float, y1: Float, radius: Float) {
        val m = pose.pose()
        val n = pose.normal()
        val x = cx.toFloat()
        val z = cz.toFloat()
        for (i in 0 until SEGMENTS) {
            // The tangent of the ring is the line normal that RenderType.lines() widens along.
            val tx = COS[i + 1] - COS[i]
            val tz = SIN[i + 1] - SIN[i]
            segment(m, n, out, x, z, y0, radius, i, tx, tz)
            segment(m, n, out, x, z, y1, radius, i, tx, tz)
        }
    }

    @Suppress("LongParameterList") // Camera-relative values stay separate to avoid allocation.
    private fun segment(m: Matrix4f, n: Matrix3f, out: VertexConsumer, x: Float, z: Float, y: Float, radius: Float, i: Int, tx: Float, tz: Float) {
        out.vertex(m, x + COS[i] * radius, y, z + SIN[i] * radius).color(TEAL_R, TEAL_G, TEAL_B, LINE_ALPHA).normal(n, tx, 0f, tz).endVertex()
        out.vertex(m, x + COS[i + 1] * radius, y, z + SIN[i + 1] * radius).color(TEAL_R, TEAL_G, TEAL_B, LINE_ALPHA).normal(n, tx, 0f, tz).endVertex()
    }

    private fun corner(m: Matrix4f, out: VertexConsumer, x: Float, y: Float, z: Float, alpha: Float) {
        out.vertex(m, x, y, z).color(TEAL_R, TEAL_G, TEAL_B, alpha).endVertex()
    }
}
