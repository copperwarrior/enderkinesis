package org.shipwrights.enderkinesis.vine

import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.nbt.CompoundTag
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.InteractionHand
import net.minecraft.world.InteractionResult
import net.minecraft.world.InteractionResultHolder
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.entity.player.Player
import net.minecraft.world.item.BowItem
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.UseAnim
import net.minecraft.world.item.context.UseOnContext
import net.minecraft.world.level.Level
import net.minecraft.world.phys.Vec3
import org.joml.Vector3d
import org.valkyrienskies.mod.common.getShipManagingPos

class WoggakVineItem(properties: Properties) : Item(properties) {

    override fun useOn(context: UseOnContext): InteractionResult {
        val level = context.level as? ServerLevel ?: return InteractionResult.SUCCESS
        val player = context.player
        if (player is ServerPlayer && player.isShiftKeyDown && player.extendVine(context.itemInHand)) return InteractionResult.CONSUME
        val clicked = context.clickedPos.immutable()
        // The use-on hit of a ship block is in shipyard coordinates, the same frame as the Body anchor.
        val hit = level.snapToShapeAnchor(clicked, context.clickedFace, context.clickLocation)
        val blockPoint = VinePoint(clicked, Vector3d(hit.x, hit.y, hit.z), level.getShipManagingPos(clicked)?.id)
        // Before the vine pick: the vine at its own anchor is under the look too.
        if (player is ServerPlayer && !player.isShiftKeyDown && player.dropVineAt(context.itemInHand, blockPoint)) {
            return InteractionResult.CONSUME
        }
        // A vine in front of the clicked block takes the use.
        val point = player?.let { level.vinePointAtLook(it) } ?: blockPoint
        selectPoint(level, player, context.itemInHand, point)
        return InteractionResult.CONSUME
    }

    /** A vine under the look takes the use; with no target the use draws a throw, as a bow. */
    override fun use(level: Level, player: Player, hand: InteractionHand): InteractionResultHolder<ItemStack> {
        val stack = player.getItemInHand(hand)
        if (player is ServerPlayer && player.isShiftKeyDown && player.extendVine(stack)) return InteractionResultHolder.consume(stack)
        if (level is ServerLevel) {
            val point = level.vinePointAtLook(player)
            if (point != null) {
                selectPoint(level, player, stack, point)
                return InteractionResultHolder.consume(stack)
            }
        } else if (player.looksAtClientVine()) {
            return InteractionResultHolder.consume(stack)
        }
        player.startUsingItem(hand)
        return InteractionResultHolder.consume(stack)
    }

    override fun getUseDuration(stack: ItemStack): Int = THROW_USE_TICKS

    override fun getUseAnimation(stack: ItemStack): UseAnim = UseAnim.BOW

    override fun releaseUsing(stack: ItemStack, level: Level, entity: LivingEntity, timeLeft: Int) {
        if (level !is ServerLevel || entity !is ServerPlayer) return
        val drawTicks = getUseDuration(stack) - timeLeft
        if (drawTicks < MIN_THROW_DRAW_TICKS) return
        level.throwWoggakVine(entity, entity.usedItemHand, stack, BowItem.getPowerForTime(drawTicks))
    }

    /** The client's guess of the server vine pick, so that both sides agree on a throw draw. */
    private fun Player.looksAtClientVine(): Boolean {
        val eye = eyePosition
        val look = getViewVector(1f)
        return clientVineCollider.pick(Vector3d(eye.x, eye.y, eye.z), Vector3d(look.x, look.y, look.z), PICK_REACH, VineNodeRef())
    }

    private fun ServerLevel.vinePointAtLook(player: Player): VinePoint? {
        val pick = pickWoggakVine(player) ?: return null
        val node = nearestNode(pick)
        return VinePoint(BlockPos.containing(pick.hit.x, pick.hit.y, pick.hit.z), Vector3d(pick.hit), null, VineJoint(pick.vine.id, node, pick.vine.home))
    }

    private fun selectPoint(level: ServerLevel, player: Player?, stack: ItemStack, point: VinePoint) {
        val first = markOf(stack)
        if (first == null || !isIn(first, level)) {
            stack.orCreateTag.put(FIRST_KEY, point.save().apply { putString(DIMENSION_KEY, level.dimension().location().toString()) })
            return
        }
        val creative = player?.abilities?.instabuild == true
        val result = level.createWoggakVine(VinePoint.load(first), point, if (creative) Int.MAX_VALUE else stack.count)
        if (result.cost == null) {
            result.error?.let { player?.displayClientMessage(it, true) }
            return
        }
        stack.removeTagKey(FIRST_KEY)
        if (!creative) stack.shrink(result.cost)
    }

    internal companion object {
        private const val FIRST_KEY = "woggak_vine_first"
        private const val DIMENSION_KEY = "dimension"
        /** Vanilla bow use time. */
        private const val THROW_USE_TICKS = 72000

        /** The saved [VinePoint] of the first click on [stack], if any; item sync brings it to each client that sees the stack. */
        fun markOf(stack: ItemStack): CompoundTag? =
            if (stack.item is WoggakVineItem) stack.tag?.get(FIRST_KEY) as? CompoundTag else null

        fun isIn(mark: CompoundTag, level: Level): Boolean =
            mark.getString(DIMENSION_KEY) == level.dimension().location().toString()
    }
}

/** [hit] snapped to the anchor point of [face] on the block shape at [pos], in the frame of [pos]. */
internal fun ServerLevel.snapToShapeAnchor(pos: BlockPos, face: Direction, hit: Vec3): Vec3 {
    val origin = Vec3.atLowerCornerOf(pos)
    val boxes = getBlockState(pos).getShape(this, pos).toAabbs()
    return snapToFaceAnchor(boxes, face, hit.subtract(origin)).add(origin)
}
