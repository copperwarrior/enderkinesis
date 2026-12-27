package org.shipwrights.enderkinesis.item

import net.minecraft.ChatFormatting
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.network.chat.Component
import net.minecraft.resources.ResourceLocation
import net.minecraft.sounds.SoundEvent
import net.minecraft.sounds.SoundEvents
import net.minecraft.stats.Stats
import net.minecraft.util.StringUtil
import net.minecraft.world.InteractionHand
import net.minecraft.world.InteractionResultHolder
import net.minecraft.core.particles.ParticleTypes
import net.minecraft.server.level.ServerLevel
import net.minecraft.sounds.SoundSource
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.item.enchantment.Enchantment
import net.minecraft.world.item.enchantment.EnchantmentHelper
import org.shipwrights.enderkinesis.enchantment.DrinkingHornEnchantment
import org.shipwrights.enderkinesis.registry.EKEnchantments
import net.minecraft.world.effect.MobEffectInstance
import net.minecraft.world.entity.SlotAccess
import net.minecraft.world.entity.player.Player
import net.minecraft.world.inventory.ClickAction
import net.minecraft.world.inventory.Slot
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.item.TooltipFlag
import net.minecraft.world.item.UseAnim
import net.minecraft.world.item.alchemy.PotionUtils
import net.minecraft.world.level.Level
import net.minecraft.world.level.gameevent.GameEvent

class DrinkingHornItem(props: Properties) : Item(props) {

    override fun overrideStackedOnOther(stack: ItemStack, slot: Slot, action: ClickAction, player: Player): Boolean {
        if (action != ClickAction.SECONDARY || !slot.allowModification(player)) return false
        val source = slot.item
        if (!source.isDrinkablePotion() || stack.hornPool().drinks >= stack.hornCapacity()) return false
        stack.store(source)
        if (source.count == 1) slot.set(ItemStack(Items.GLASS_BOTTLE)) else { source.shrink(1); player.giveBottle() }
        player.playSound(SoundEvents.BOTTLE_EMPTY, 0.8f, 1.0f)
        return true
    }

    override fun overrideOtherStackedOnMe(
        stack: ItemStack, other: ItemStack, slot: Slot, action: ClickAction, player: Player, access: SlotAccess,
    ): Boolean {
        if (action != ClickAction.SECONDARY || !slot.allowModification(player)) return false
        if (!other.isDrinkablePotion() || stack.hornPool().drinks >= stack.hornCapacity()) return false
        stack.store(other)
        if (other.count == 1) access.set(ItemStack(Items.GLASS_BOTTLE)) else { other.shrink(1); player.giveBottle() }
        player.playSound(SoundEvents.BOTTLE_EMPTY, 0.8f, 1.0f)
        return true
    }

    override fun use(level: Level, player: Player, hand: InteractionHand): InteractionResultHolder<ItemStack> {
        val stack = player.getItemInHand(hand)
        if (stack.hornPool().isEmpty) return InteractionResultHolder.pass(stack)
        player.startUsingItem(hand)
        return InteractionResultHolder.consume(stack)
    }

    override fun finishUsingItem(stack: ItemStack, level: Level, entity: LivingEntity): ItemStack {
        val pool = stack.hornPool()
        if (pool.isEmpty) return stack
        val (given, rest) = pool.drink()
        if (!level.isClientSide) {
            val allies = if (stack.enchantLevel(EKEnchantments.HEALTH_TO_THE_COMPANY.get()) > 0) alliesOf(entity) else emptyList()
            val shares = HornPool.companyShares(given, allies.size + 1)
            shares.holder.forEach { entity.applyEntry(it) }
            for (ally in allies) shares.ally.forEach { ally.applyEntry(it) }
            if (allies.isNotEmpty()) cheer(level, entity, allies)
        }
        if (entity is Player) entity.awardStat(Stats.ITEM_USED.get(this))
        // Creative drinks keep the pool, like vanilla potions.
        if (!(entity is Player && entity.abilities.instabuild)) stack.setPool(rest)
        entity.gameEvent(GameEvent.DRINK)
        return stack
    }

    override fun isEnchantable(stack: ItemStack): Boolean = stack.count == 1

    override fun getEnchantmentValue(): Int = ENCHANTABILITY

    // Roll first: the per-tick cost stays one random call.
    override fun inventoryTick(stack: ItemStack, level: Level, entity: Entity, slot: Int, selected: Boolean) {
        if (level.isClientSide || entity !is Player || !HornPool.shouldRefill(level.random.nextDouble())) return
        if (stack.enchantLevel(EKEnchantments.PERPETUAL_STEW.get()) == 0) return
        stack.hornPool().refill(stack.hornCapacity())?.let(stack::setPool)
    }

    override fun getUseAnimation(stack: ItemStack): UseAnim = UseAnim.DRINK

    override fun getUseDuration(stack: ItemStack): Int = USE_TICKS

    override fun getDrinkingSound(): SoundEvent = SoundEvents.GENERIC_DRINK

    override fun getEatingSound(): SoundEvent = SoundEvents.GENERIC_DRINK

    override fun appendHoverText(stack: ItemStack, level: Level?, tooltip: MutableList<Component>, flag: TooltipFlag) {
        val pool = stack.hornPool()
        if (pool.isEmpty) {
            tooltip.add(Component.translatable("item.enderkinesis.drinking_horn.empty").withStyle(ChatFormatting.GRAY))
            return
        }
        for (entry in pool.perDrink()) {
            val effect = entry.effect() ?: continue
            val name = Component.translatable(effect.descriptionId).let { base ->
                if (entry.amplifier > 0) base.append(" ").append(Component.translatable("potion.potency.${entry.amplifier}")) else base
            }
            val line = if (effect.isInstantenous) {
                if (entry.total > 1) name.append(" x${entry.total}") else name
            } else {
                name.append(" (${StringUtil.formatTickDuration(entry.total)})")
            }
            tooltip.add(line.withStyle(effect.category.tooltipFormatting))
        }
        val key = if (pool.drinks == 1) "item.enderkinesis.drinking_horn.drinks.one" else "item.enderkinesis.drinking_horn.drinks"
        tooltip.add(Component.translatable(key, pool.drinks).withStyle(ChatFormatting.GRAY))
    }

    private fun ItemStack.store(potion: ItemStack) {
        val entries = PotionUtils.getMobEffects(potion).map {
            // An instant effect counts as one use; its duration field is meaningless.
            PoolEntry(it.effect.id(), it.amplifier, if (it.effect.isInstantenous) 1 else it.duration)
        }
        setPool(hornPool().add(entries, PotionUtils.getColor(potion), hornCapacity()))
    }

    private fun LivingEntity.applyEntry(entry: PoolEntry) {
        val effect = entry.effect() ?: return
        if (effect.isInstantenous) {
            repeat(entry.total.coerceAtMost(INSTANT_CAP)) { effect.applyInstantenousEffect(this, this, this, entry.amplifier, 1.0) }
        } else {
            addEffect(MobEffectInstance(effect, entry.total, entry.amplifier))
        }
    }

    // Allies: players in the holder's team, or teamless players when the holder has none. Mixed team and no-team is not allied.
    private fun alliesOf(holder: LivingEntity): List<Player> {
        val box = holder.boundingBox.inflate(COMPANY_RADIUS)
        val team = holder.team
        return holder.level().getEntitiesOfClass(Player::class.java, box) { other ->
            other !== holder && other.isAlive && !other.isSpectator &&
                other.distanceToSqr(holder) <= COMPANY_RADIUS * COMPANY_RADIUS &&
                if (team == null) other.team == null else team.isAlliedTo(other.team)
        }.take(MAX_ALLIES)
    }

    private fun cheer(level: Level, holder: LivingEntity, allies: List<Player>) {
        level.playSound(null, holder.blockPosition(), SoundEvents.NOTE_BLOCK_CHIME.value(), SoundSource.PLAYERS, 0.7f, 1.4f)
        val server = level as? ServerLevel ?: return
        for (ally in allies) server.sendParticles(ParticleTypes.HAPPY_VILLAGER, ally.x, ally.eyeY, ally.z, 4, 0.3, 0.3, 0.3, 0.0)
    }

    /** Forge IForgeItem hook; common compiles against vanilla, so this can't say `override`. */
    @Suppress("unused") // Called by Forge through JVM dispatch.
    fun canApplyAtEnchantingTable(stack: ItemStack, enchantment: Enchantment): Boolean =
        acceptsAtTable(enchantment) || enchantment.category.canEnchant(stack.item)

    private fun Player.giveBottle() {
        val bottle = ItemStack(Items.GLASS_BOTTLE)
        if (!inventory.add(bottle)) drop(bottle, false)
    }

    companion object {
        const val USE_TICKS = 32

        /** Fabric's table asks only the category, so a mixin asks this. Forge uses canApplyAtEnchantingTable. */
        @JvmStatic
        fun acceptsAtTable(enchantment: Enchantment): Boolean = enchantment is DrinkingHornEnchantment
        const val COMPANY_RADIUS = 6.0
        private const val MAX_ALLIES = 16
        private const val INSTANT_CAP = 16
        private const val ENCHANTABILITY = 15

        private fun ItemStack.isDrinkablePotion(): Boolean = `is`(Items.POTION)

        private fun net.minecraft.world.effect.MobEffect.id(): String = BuiltInRegistries.MOB_EFFECT.getKey(this).toString()

        private fun PoolEntry.effect() = ResourceLocation.tryParse(id)?.let(BuiltInRegistries.MOB_EFFECT::get)
    }
}

fun ItemStack.enchantLevel(enchantment: Enchantment): Int = EnchantmentHelper.getItemEnchantmentLevel(enchantment, this)

fun ItemStack.hornCapacity(): Int = HornPool.capacity(enchantLevel(EKEnchantments.DEEP_DRAUGHT.get()))

fun ItemStack.hornPool(): HornPool = HornPool.load(tag?.getCompound(HornPool.NBT_ROOT)?.takeIf { it.contains(HornPool.NBT_DRINKS) })

fun ItemStack.setPool(pool: HornPool) {
    if (pool.isEmpty && pool.mix.isEmpty()) removeTagKey(HornPool.NBT_ROOT) else orCreateTag.put(HornPool.NBT_ROOT, pool.save())
}
