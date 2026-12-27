package org.shipwrights.enderkinesis.client

import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.blaze3d.vertex.PoseStack
import net.minecraft.client.Minecraft
import net.minecraft.client.model.HumanoidModel
import net.minecraft.client.model.geom.ModelPart
import net.minecraft.world.entity.LivingEntity
import org.joml.Matrix4f
import org.joml.Quaternionf
import org.joml.Vector3d
import org.joml.Vector3f
import org.shipwrights.enderkinesis.broomstick.BroomstickSeat
import org.shipwrights.enderkinesis.util.riddenShip
import org.valkyrienskies.core.api.ships.ClientShip
import org.valkyrienskies.mod.common.getEnclosingShip
import org.valkyrienskies.mod.common.getShipManagingPos
import java.util.UUID

/** Gives [CoatTailState] the wearer as the level draws it, and turns the `robe` part to the result. */
internal class CoatTailPose {

    private class Wearer {
        val tail = CoatTailState()
        /** A point of the ship: the ship's own centre moves when its blocks change. */
        val anchor = Vector3d()
        var anchorShip = CoatTailInput.WORLD
    }

    private val wearers = HashMap<UUID, Wearer>()
    private val input = CoatTailInput()
    private val scratch = CoatTailScratch()
    private val model = Matrix4f()
    private val toFrame = Quaternionf()
    private val place = Vector3f()
    private val across = Vector3f()
    private val back = Vector3f()
    private val direction = Vector3f()
    private val shipPoint = Vector3d()

    fun clear() = wearers.clear()

    /** [wind] is in world axes, [backGust] blows backward from the wearer. The two are in blocks per second. */
    fun apply(
        matrices: PoseStack, pose: HumanoidModel<LivingEntity>, robe: ModelPart,
        entity: LivingEntity, wind: Vector3f, backGust: Float,
    ) {
        direction.set(CoatTailState.REST)
        // Only the level pass has a world place. A shader pack's shadow pass draws from the light.
        if (SpellCubeFx.drawingLevel && !IrisCompat.isRenderingShadowPass()) {
            val near = place(matrices, pose.young)
            if (near > 0f) {
                val wearer = wearers.getOrPut(entity.uuid) { Wearer() }
                fill(wearer, pose, entity, wind, backGust)
                wearer.tail.advance(input, scratch)
                wearer.tail.direction(direction)
                CoatTailState.REST.lerp(direction, near, direction).normalize()
            } else {
                wearers.remove(entity.uuid)
            }
        } else {
            wearers[entity.uuid]?.tail?.direction(direction)
        }
        scratch.angles(direction, across)
        robe.setRotation(across.x, across.y, across.z)
    }

    /** Puts the wearer in [model] and [place], in world axes from the camera. Returns the weight of the motion. */
    private fun place(matrices: PoseStack, young: Boolean): Float {
        // The pose stack has the ship, the body yaw, the glide and the swim already. Only the view must go.
        model.identity().set3x3(RenderSystem.getInverseViewRotationMatrix()).mulAffine(matrices.last().pose())
        // As AgeableListModel does for the body parts of a baby.
        if (young) model.scale(BABY_SCALE).translate(0f, BABY_OFFSET, 0f)
        model.scale(PIXEL)
        model.getTranslation(place)
        model.setTranslation(0f, 0f, 0f)
        return ((FAR - place.length()) / FADE).coerceIn(0f, 1f)
    }

    private fun fill(
        wearer: Wearer, pose: HumanoidModel<LivingEntity>, entity: LivingEntity, wind: Vector3f, backGust: Float,
    ) {
        val camera = Minecraft.getInstance().gameRenderer.mainCamera.position
        input.origin.set(camera.x + place.x, camera.y + place.y, camera.z + place.z)
        model.transformDirection(across.set(1f, 0f, 0f))
        // Level with the world in each pose: a glide turns the model's own back to the sky.
        back.set(across.z, 0f, -across.x)
        if (back.lengthSquared() > MIN_BACK_SQR * across.lengthSquared()) back.normalize() else back.zero()
        input.gravity.set(0f, -CoatTailState.REST.y, 0f).fma(CoatTailState.REST.z, back)
        input.air.set(wind).fma(backGust, back)

        enterFrame(wearer, shipOf(entity))
        val body = input.body
        body.model.rotation(toFrame).mulAffine(model)
        toFrame.transform(input.gravity)
        toFrame.transform(input.air)
        part(body.model, pose.body, body.body)
        part(body.model, pose.leftLeg, body.leftLeg)
        part(body.model, pose.rightLeg, body.rightLeg)
        input.floorY = when {
            pose.riding -> SEAT_Y
            !entity.onGround() -> CoatTailInput.NO_FLOOR
            entity.isCrouching -> FEET_Y - CROUCH_DROP
            else -> FEET_Y
        }
        // The entity's clock: it stops with the game, and it is the same for each pass of one frame.
        input.seconds = (entity.tickCount + Minecraft.getInstance().frameTime.toDouble()) / TICKS_PER_SECOND
    }

    /** The air on a ship moves with the ship, so its travel and its turns do not blow the tail. */
    private fun enterFrame(wearer: Wearer, ship: ClientShip?) {
        if (ship == null) {
            input.frameId = CoatTailInput.WORLD
            wearer.anchorShip = CoatTailInput.WORLD
            input.frameToWorld.identity()
            toFrame.identity()
            return
        }
        val transform = ship.renderTransform
        if (wearer.anchorShip != ship.id) {
            wearer.anchorShip = ship.id
            wearer.anchor.set(transform.positionInShip)
        }
        input.frameId = ship.id
        input.frameToWorld.set(transform.shipToWorldRotation)
        input.frameToWorld.conjugate(toFrame)
        input.origin.sub(transform.shipToWorld.transformPosition(wearer.anchor, shipPoint))
        transform.shipToWorldRotation.transformInverse(input.origin)
    }

    private fun shipOf(entity: LivingEntity): ClientShip? {
        // A broomstick is a ship also, but its rider sits in the open air.
        if (entity.vehicle is BroomstickSeat) return null
        val ship = (if (entity.isPassenger || entity.isSleeping) entity.riddenShip() else null)
            ?: entity.getEnclosingShip()
            ?: entity.level().getShipManagingPos(entity.blockPosition())
        return ship as? ClientShip
    }

    private fun part(parent: Matrix4f, part: ModelPart, out: Matrix4f) {
        out.set(parent).translate(part.x, part.y, part.z).rotateZYX(part.zRot, part.yRot, part.xRot)
            .scale(part.xScale, part.yScale, part.zScale)
    }

    companion object {
        private const val PIXEL = 1f / 16f
        private const val BABY_SCALE = 0.5f
        private const val BABY_OFFSET = 24f / 16f
        private const val TICKS_PER_SECOND = 20.0
        private const val MIN_BACK_SQR = 0.01f

        /** Blocks from the camera. The motion fades to the rest pose over [FADE], so no tail jumps. */
        private const val FAR = 32f
        private const val FADE = 4f

        // Model pixels. The player renderer draws a sneaking player 0.125 blocks lower.
        private const val FEET_Y = 24f
        private const val CROUCH_DROP = 2.13f
        private const val SEAT_Y = 13.7f
    }
}
