package org.shipwrights.enderkinesis.broomstick

import com.mojang.logging.LogUtils
import dev.architectury.event.events.common.LifecycleEvent
import dev.architectury.networking.NetworkManager
import io.netty.buffer.Unpooled
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.network.chat.Component
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.sounds.SoundSource
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.state.properties.BlockStateProperties
import net.minecraft.world.phys.Vec3
import org.shipwrights.enderkinesis.EnderkinesisMod
import org.shipwrights.enderkinesis.registry.EKSounds
import org.shipwrights.enderkinesis.ritual.Ritual
import org.shipwrights.enderkinesis.util.onServerPostTick
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.assembly.AssemblyException
import org.valkyrienskies.mod.common.assembly.ShipAssembler
import org.valkyrienskies.mod.common.toWorldCoordinates

/**
 * Broomstick circles that show their build region, after the first lighting. Server thread only. Not saved: after a
 * restart the next lighting is a first lighting again.
 */
@OptIn(GameTickOnly::class)
object BroomstickCircles {

    private val LOG = LogUtils.getLogger()

    val S2C_SHOW: ResourceLocation = EnderkinesisMod.id("broomstick/show_region")
    val S2C_HIDE: ResourceLocation = EnderkinesisMod.id("broomstick/hide_region")

    private const val CHECK_INTERVAL = 10
    private const val SHOW_RANGE = 96.0
    private const val MESSAGE_RANGE = 16.0

    class Circle internal constructor(val level: ServerLevel, val center: BlockPos, val ritual: Ritual, val effect: BroomstickRitual) {
        // Players whose client has the region. A player that leaves the level loses it on the client.
        internal val shownTo = HashSet<ServerPlayer>()
    }

    private val circles = ArrayList<Circle>()

    fun init() {
        onServerPostTick { server -> if (server.tickCount % CHECK_INTERVAL == 0) check() }
        LifecycleEvent.SERVER_STOPPED.register { _ -> circles.clear() }
        BroomstickShrink.init()
    }

    fun find(level: ServerLevel, center: BlockPos): Circle? = circles.firstOrNull { it.level === level && it.center == center }

    fun open(level: ServerLevel, center: BlockPos, ritual: Ritual, effect: BroomstickRitual) {
        val circle = Circle(level, center, ritual, effect)
        circles.add(circle)
        showToNear(circle)
    }

    /** The second lighting: build the broomstick, or tell the players near the circle what is wrong. */
    fun tryBuild(circle: Circle) {
        if (circle !in circles || !holds(circle)) return
        val level = circle.level
        val build = level.checkBroomstickBuild(circle.center, circle.effect)
        if (build is BroomstickBuild.Failed) {
            fizzle(circle, build.fault.key)
            return
        }
        val ready = build as BroomstickBuild.Ready
        val assembled = try {
            ShipAssembler.assembleToShipFull(level, ready.blocks, 1.0)
        } catch (e: AssemblyException) {
            LOG.warn("Ritual of the Broomstick at {}: assembly failed", circle.center, e)
            fizzle(circle, "message.enderkinesis.broomstick.no_hold")
            return
        }
        close(circle)
        BroomstickShrink.start(level, assembled, ready, circle.effect)
    }

    /** A failed build: the region hides and only the heart candle goes out; the ring stays lit. */
    private fun fizzle(circle: Circle, key: String) {
        tell(circle, key)
        close(circle)
        val level = circle.level
        val c = circle.center
        // The lighting already put it out; a player may have lit it again in the tick between.
        val state = level.getBlockState(c)
        if (state.hasProperty(BlockStateProperties.LIT) && state.getValue(BlockStateProperties.LIT)) {
            level.setBlock(c, state.setValue(BlockStateProperties.LIT, false), Block.UPDATE_ALL)
        }
        level.playSound(null, c.x + 0.5, c.y + 0.5, c.z + 0.5, EKSounds.BROOMSTICK_FIZZLE.get(), SoundSource.BLOCKS, 1f, 1f)
    }

    private fun close(circle: Circle) {
        circles.remove(circle)
        for (player in circle.shownTo) {
            if (player.isRemoved || player.level() !== circle.level) continue
            NetworkManager.sendToPlayer(player, S2C_HIDE, FriendlyByteBuf(Unpooled.buffer()).writeBlockPos(circle.center))
        }
    }

    /** The circle still stands: the center block is there and the candles are lit. An unloaded circle waits. */
    private fun holds(circle: Circle): Boolean {
        val level = circle.level
        // The whole circle must be loaded: a match on an unloaded chunk would load it.
        val reach = circle.effect.region.reach
        val c = circle.center
        val chunks = level.chunkSource
        // At most 2 by 2 chunks for a 15-block circle.
        for (cx in SectionPos.blockToSectionCoord(c.x - reach)..SectionPos.blockToSectionCoord(c.x + reach)) {
            for (cz in SectionPos.blockToSectionCoord(c.z - reach)..SectionPos.blockToSectionCoord(c.z + reach)) {
                if (!chunks.hasChunk(cx, cz)) return true
            }
        }
        return circle.ritual.center.isTemplateCenter(level.getBlockState(circle.center)) && circle.ritual.match(level, circle.center) >= 0
    }

    private fun check() {
        if (circles.isEmpty()) return
        for (i in circles.size - 1 downTo 0) {
            val circle = circles[i]
            if (circle.level.server.getLevel(circle.level.dimension()) !== circle.level || !holds(circle)) {
                close(circle)
                continue
            }
            circle.shownTo.removeIf { it.isRemoved || it.level() !== circle.level }
            showToNear(circle)
        }
    }

    private fun showToNear(circle: Circle) {
        val at = worldCenter(circle)
        val region = circle.effect.region
        for (player in circle.level.players()) {
            if (player in circle.shownTo || player.distanceToSqr(at) > SHOW_RANGE * SHOW_RANGE) continue
            val buf = FriendlyByteBuf(Unpooled.buffer())
            buf.writeBlockPos(circle.center)
            buf.writeFloat(region.maxLength.toFloat())
            buf.writeFloat(region.maxWidth.toFloat())
            NetworkManager.sendToPlayer(player, S2C_SHOW, buf)
            circle.shownTo.add(player)
        }
    }

    private fun tell(circle: Circle, key: String) {
        val at = worldCenter(circle)
        for (player in circle.level.players()) {
            if (player.distanceToSqr(at) <= MESSAGE_RANGE * MESSAGE_RANGE) player.displayClientMessage(Component.translatable(key), true)
        }
    }

    private fun worldCenter(circle: Circle): Vec3 = circle.level.toWorldCoordinates(Vec3.atCenterOf(circle.center))
}
