package org.shipwrights.enderkinesis.body

import dev.architectury.event.events.common.PlayerEvent
import dev.architectury.networking.NetworkManager
import java.util.UUID
import net.minecraft.core.BlockPos
import net.minecraft.core.particles.BlockParticleOption
import net.minecraft.core.particles.ParticleTypes
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.sounds.SoundSource
import net.minecraft.util.valueproviders.UniformInt
import net.minecraft.world.entity.ExperienceOrb
import net.minecraft.world.entity.item.ItemEntity
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.enchantment.EnchantmentHelper
import net.minecraft.world.item.enchantment.Enchantments
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.LevelEvent
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.phys.Vec3
import org.joml.Vector3d
import org.joml.Vector3dc
import org.shipwrights.enderkinesis.registry.EKItems
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.shipObjectWorld

/** Mining a concretion body: the old Mundane Stone ore's time and tool tier, its drop and its XP. */
@OptIn(GameTickOnly::class, VsBeta::class)
object MundaneConcretionMining {

    val XP: UniformInt = UniformInt.of(3, 7)

    /** Eye to body surface; vanilla reach is about 4.5 with some slack for ping. */
    private const val MAX_RANGE = 6.0

    /** Four times diamond ore: about 2.25 s with a plain diamond pickaxe. */
    private const val HARDNESS = 12f

    private const val HIT_VOLUME = 0.5f
    private const val HIT_PITCH = 0.8f
    private const val HIT_PARTICLES = 4
    private const val ORE_TOOL_DIVISOR = 30f
    private const val WRONG_TOOL_DIVISOR = 100f

    // Server thread only. One mining tick for each player in each game tick, whatever the packet rate.
    private val lastMineTick = HashMap<UUID, Long>()

    private val ORE: BlockState get() = Blocks.DIAMOND_ORE.defaultBlockState()

    /** Placeholder look of the lump, for its hit and break particles and sounds. */
    private val LOOK: BlockState get() = Blocks.POLISHED_ANDESITE.defaultBlockState()

    fun init() {
        NetworkManager.registerReceiver(NetworkManager.Side.C2S, MundaneConcretionNetwork.MINE) { buf, ctx ->
            val bodyId = buf.readLong()
            val player = ctx.player as? ServerPlayer ?: return@registerReceiver
            ctx.queue { mine(player, bodyId) }
        }
        PlayerEvent.PLAYER_QUIT.register { player -> lastMineTick.remove(player.uuid) }
    }

    fun clearSession() = lastMineTick.clear()

    private fun mine(player: ServerPlayer, bodyId: Long) {
        val level = player.serverLevel()
        if (player.isSpectator || !player.isAlive) return
        val data = MundaneConcretions.get(level, bodyId) ?: return
        val now = level.gameTime
        if (lastMineTick.put(player.uuid, now) == now) return
        val body = level.shipObjectWorld.allBodies.getById(bodyId) ?: return
        val centre = body.kinematics.position
        val eye = player.eyePosition
        val local = body.kinematics.transform.toModel.transformPosition(Vector3d(eye.x, eye.y, eye.z))
        if (concretionDistance(local.x, local.y, local.z) * body.kinematics.scaling.x() > MAX_RANGE) return
        val cell = BlockPos.containing(centre.x(), centre.y(), centre.z())
        // Vanilla's block-break gates: adventure mode (CanDestroy against the host block) and spawn protection.
        if (player.blockActionRestricted(level, cell, player.gameMode.gameModeForPlayer) || !level.mayInteract(player, cell)) return
        if (player.abilities.instabuild) {
            breakApart(level, data, centre, cell, player, drops = false)
            return
        }
        val since = if (data.lastHitTick == MundaneConcretionData.NEVER) CONCRETION_MAX_HIT_TICKS.toLong() else now - data.lastHitTick
        data.lastHitTick = now
        data.mined += miningCredit(progressPerTick(player, level, cell), since)
        level.playSound(null, centre.x(), centre.y(), centre.z(), LOOK.soundType.hitSound, SoundSource.BLOCKS, HIT_VOLUME, HIT_PITCH)
        level.sendParticles(BlockParticleOption(ParticleTypes.BLOCK, LOOK), centre.x(), centre.y(), centre.z(), HIT_PARTICLES, 0.2, 0.2, 0.2, 0.05)
        if (data.mined >= 1f) breakApart(level, data, centre, cell, player, drops = canHarvest(player))
    }

    /** Diamond ore's break rule at [HARDNESS], with the tool rule of the old ore: a diamond-tier pickaxe or better. */
    private fun progressPerTick(player: ServerPlayer, level: ServerLevel, cell: BlockPos): Float {
        val ore = ORE
        val asOre = ore.getDestroyProgress(player, level, cell) * ore.getDestroySpeed(level, cell) / HARDNESS
        val oreDivisor = if (player.hasCorrectToolForDrops(ore)) ORE_TOOL_DIVISOR else WRONG_TOOL_DIVISOR
        val ownDivisor = if (canHarvest(player)) ORE_TOOL_DIVISOR else WRONG_TOOL_DIVISOR
        return asOre * oreDivisor / ownDivisor
    }

    /** Obsidian is vanilla's needs_diamond_tool pickaxe block, so its tool check is the diamond-tier rule on both loaders. */
    private fun canHarvest(player: ServerPlayer): Boolean = player.hasCorrectToolForDrops(Blocks.OBSIDIAN.defaultBlockState())

    // Block.dropResources gives XP on Fabric but not on Forge, so the XP is given here.
    private fun breakApart(
        level: ServerLevel, data: MundaneConcretionData, centre: Vector3dc, cell: BlockPos, player: ServerPlayer, drops: Boolean,
    ) {
        val tool = player.mainHandItem
        if (drops) {
            val item = ItemEntity(level, centre.x(), centre.y(), centre.z(), ItemStack(EKItems.MUNDANE_STONE.get()))
            item.setDefaultPickUpDelay()
            level.addFreshEntity(item)
            if (EnchantmentHelper.getItemEnchantmentLevel(Enchantments.SILK_TOUCH, tool) == 0) {
                ExperienceOrb.award(level, Vec3(centre.x(), centre.y(), centre.z()), XP.sample(level.random))
            }
        }
        if (!player.abilities.instabuild) tool.mineBlock(level, ORE, cell, player)
        level.levelEvent(LevelEvent.PARTICLES_DESTROY_BLOCK, cell, Block.getId(LOOK))
        MundaneConcretions.remove(level, data)
    }
}
