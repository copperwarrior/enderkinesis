package org.shipwrights.enderkinesis

import dev.architectury.hooks.item.tool.AxeItemHooks
import dev.architectury.registry.ReloadListenerRegistry
import net.minecraft.world.level.block.entity.BlockEntityType
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.ComposterBlock
import org.shipwrights.enderkinesis.mixin.FireBlockInvoker
import net.minecraft.server.packs.PackType
import net.minecraft.resources.ResourceLocation
import org.shipwrights.enderkinesis.compat.create.CreateCompat
import org.shipwrights.enderkinesis.dimension.DimensionFilter
import org.shipwrights.enderkinesis.dimension.SselithChatTeleport
import org.shipwrights.enderkinesis.dimension.SselithMadness
import org.shipwrights.enderkinesis.dimension.SselithRepertoryChunkGenerator
import org.shipwrights.enderkinesis.dimension.SselithMadnessChat
import org.shipwrights.enderkinesis.dimension.SselithMadnessTomeSummon
import org.shipwrights.enderkinesis.item.TomeOfBindingItem
import org.shipwrights.enderkinesis.item.TomeOfChainingItem
import org.shipwrights.enderkinesis.item.TomeOfCouplingItem
import org.shipwrights.enderkinesis.item.TomeOfElasticityItem
import org.shipwrights.enderkinesis.item.TomeOfSignalItem
import org.shipwrights.enderkinesis.item.TomeOfSpringItem
import org.shipwrights.enderkinesis.item.TomeOfDisintegrationItem
import org.shipwrights.enderkinesis.item.TomeOfHingingItem
import org.shipwrights.enderkinesis.item.TomeOfPullingItem
import org.shipwrights.enderkinesis.item.TomeOfPushingItem
import org.shipwrights.enderkinesis.item.TomeOfTransportationItem
import org.shipwrights.enderkinesis.item.TomeOfVacuumItem
import org.shipwrights.enderkinesis.item.TomeOfVentriloquismItem
import org.shipwrights.enderkinesis.item.WyllandTomeManager
import org.shipwrights.enderkinesis.item.WyllandTomeNetwork
import org.shipwrights.enderkinesis.dimension.SselithVoidWrap
import org.shipwrights.enderkinesis.dimension.YgannAbyssBlockSweeper
import org.shipwrights.enderkinesis.dimension.YgannAbyssGuard
import org.shipwrights.enderkinesis.dimension.YgannAbyssVoidFade
import org.shipwrights.enderkinesis.dimension.YgannMadnessBehavior
import org.shipwrights.enderkinesis.dimension.YgannMadnessVisible
import org.shipwrights.enderkinesis.dimension.YgannMadnessOnExit
import org.shipwrights.enderkinesis.physics.CrepusculiteLatticeForceInducer
import org.shipwrights.enderkinesis.physics.WyllandTomeForceInducer
import org.shipwrights.enderkinesis.registry.EKBlockEntities
import org.shipwrights.enderkinesis.registry.EKBlocks
import org.shipwrights.enderkinesis.registry.EKChunkGenerators
import org.shipwrights.enderkinesis.registry.EKEffects
import org.shipwrights.enderkinesis.registry.EKEntities
import org.shipwrights.enderkinesis.registry.EKFeatures
import org.shipwrights.enderkinesis.registry.EKParticles
import org.shipwrights.enderkinesis.registry.EKProcessors
import org.shipwrights.enderkinesis.registry.EKCreativeTab
import org.shipwrights.enderkinesis.registry.EKItems
import org.shipwrights.enderkinesis.registry.EKPoiTypes
import org.shipwrights.enderkinesis.registry.EKSounds
import org.valkyrienskies.mod.common.vsCore
import org.valkyrienskies.core.api.VsBeta

@OptIn(VsBeta::class)
object EnderkinesisMod {
    const val MOD_ID = "enderkinesis"

    fun id(path: String): ResourceLocation = ResourceLocation(MOD_ID, path)

    @Suppress("LongMethod") // Mod-wide registration and listener wiring; the order of calls is load-bearing.
    fun init() {
        // Order matters: blocks before items (block items reference blocks); sounds before
        // items (RecordItem's constructor resolves the SoundEvent eagerly); tab last.
        // GameRules must register before any save loads so existing worlds pick the default.
        org.shipwrights.enderkinesis.registry.EKGameRules.init()

        // Fluids before blocks: on Fabric, ArchitecturyLiquidBlock reads its fluid in the constructor.
        org.shipwrights.enderkinesis.registry.EKFluids.register()
        // Before blocks: the Gas Vent block picks its Kelvin form from it.
        org.shipwrights.enderkinesis.compat.kelvin.KelvinCompat.init()
        EKBlocks.register()
        EKBlockEntities.register()
        // The Sselith lectern and wogor signs share vanilla BE types. Without their blocks in
        // validBlocks, BlockEntityType.isValid rejects the BE and its contents vanish on chunk reload.
        // `listen`, not `get`: on Forge the block does not exist until the registry event.
        EKBlocks.SSELITH_LECTERN.listen { augmentValidBlocks(BlockEntityType.LECTERN, it) }
        EKBlocks.WOGOR_SIGN.listen { augmentValidBlocks(BlockEntityType.SIGN, it) }
        EKBlocks.WOGOR_WALL_SIGN.listen { augmentValidBlocks(BlockEntityType.SIGN, it) }
        EKBlocks.WOGOR_HANGING_SIGN.listen { augmentValidBlocks(BlockEntityType.HANGING_SIGN, it) }
        EKBlocks.WOGOR_WALL_HANGING_SIGN.listen { augmentValidBlocks(BlockEntityType.HANGING_SIGN, it) }
        dev.architectury.event.events.common.LifecycleEvent.SETUP.register {
            AxeItemHooks.addStrippable(EKBlocks.WOGOR_LOG.get(), EKBlocks.STRIPPED_WOGOR_LOG.get())
            AxeItemHooks.addStrippable(EKBlocks.WOGOR_WOOD.get(), EKBlocks.STRIPPED_WOGOR_WOOD.get())
            (Blocks.FIRE as FireBlockInvoker).`enderkinesis$setFlammable`(EKBlocks.WEJE_VINE.get(), 15, 100)
            ComposterBlock.COMPOSTABLES.put(EKItems.WEJE_VINE_ITEM.get(), 0.5f)
            org.shipwrights.enderkinesis.registry.EKPotions.registerBrewing()
        }
        EKSounds.register()
        // Instruments resolve their sound-event holder at construction time, so must come after sounds.
        org.shipwrights.enderkinesis.registry.EKInstruments.register()
        // Entities before items: on Fabric, ArchitecturyMobBucketItem reads its entity type in the constructor.
        EKEntities.register()
        EKItems.register()
        org.shipwrights.enderkinesis.registry.EKRecipeSerializers.register()
        org.shipwrights.enderkinesis.registry.EKMenus.register()
        EKCreativeTab.register()
        // Trades depend on EKItems being registered (the scroll is the
        // trade output); vanilla TRADES map is mutated directly so this
        // takes effect for all subsequent villager refreshes.
        org.shipwrights.enderkinesis.registry.EKVillagerTrades.init()
        EKFeatures.register()
        EKParticles.register()
        EKEffects.register()
        // Potions read their effects, so they come after.
        org.shipwrights.enderkinesis.registry.EKPotions.register()
        org.shipwrights.enderkinesis.registry.EKEnchantments.register()
        EKProcessors.register()
        org.shipwrights.enderkinesis.registry.EKLootFunctions.register()
        org.shipwrights.enderkinesis.registry.EKStructures.register()
        org.shipwrights.enderkinesis.registry.EKStructurePlacements.register()
        EKChunkGenerators.register()
        org.shipwrights.enderkinesis.dimension.WohlonWorldSeed.init()
        EKPoiTypes.register()

        org.shipwrights.enderkinesis.block.WohlonnogondoniaCatastrophe.registerLifecycleHooks()
        org.shipwrights.enderkinesis.block.WogorBudTargetData.init()

        // Saved: VS2 can simulate a loaded ship before the lattice chunk ticks; a transient inducer let it fall.
        vsCore.registerAttachment(
            vsCore.newAttachmentRegistrationBuilder(CrepusculiteLatticeForceInducer::class.java)
                .useJacksonSerializer()
                .build()
        )
        // Transient: only live while the player is actively holding the tome.
        vsCore.registerAttachment(
            vsCore.newAttachmentRegistrationBuilder(WyllandTomeForceInducer::class.java)
                .useTransientSerializer()
                .build()
        )
        // Transient: the cradle block entity republishes its target and refreshes it each server tick.
        vsCore.registerAttachment(
            vsCore.newAttachmentRegistrationBuilder(org.shipwrights.enderkinesis.physics.QuiescentCradleHold::class.java)
                .useTransientSerializer()
                .build()
        )
        // Saved with the ship (default serializer), so a stale hold restores after a crash.
        vsCore.registerAttachment(org.shipwrights.enderkinesis.physics.ShipGravityHold::class.java)
        // Saved: the multiplier must survive a reload. VS2 throws on setAttachment for a class that is not registered.
        vsCore.registerAttachment(org.shipwrights.enderkinesis.item.DensityAttachment::class.java)
        vsCore.registerAttachment(org.shipwrights.enderkinesis.broomstick.BroomstickShip::class.java)
        // Transient: BroomstickShips makes it again from the saved BroomstickShip mark, and refreshes its input each tick.
        vsCore.registerAttachment(
            vsCore.newAttachmentRegistrationBuilder(org.shipwrights.enderkinesis.broomstick.BroomstickFlight::class.java)
                .useTransientSerializer()
                .build()
        )
        // Transient: BindingRootsMerger overwrites the force each server tick from the live
        // pair set; stale state across reload is harmless because the merger re-scans anyway.
        vsCore.registerAttachment(
            vsCore.newAttachmentRegistrationBuilder(org.shipwrights.enderkinesis.physics.BindingRootsPullAttachment::class.java)
                .useTransientSerializer()
                .build()
        )
        // Transient: each writing Oarscribe refreshes its drive each server tick, and the drive expires by itself.
        vsCore.registerAttachment(
            vsCore.newAttachmentRegistrationBuilder(org.shipwrights.enderkinesis.physics.OarscribeRail::class.java)
                .useTransientSerializer()
                .build()
        )
        // Transient: FusionManager refreshes the target each server tick, and the pull expires by itself.
        vsCore.registerAttachment(
            vsCore.newAttachmentRegistrationBuilder(org.shipwrights.enderkinesis.physics.FusionPullAttachment::class.java)
                .useTransientSerializer()
                .build()
        )
        // Transient: RodLevitationAttachment lives for the 4-second lift window OR a
        // single phys tick of nudge. Either way it doesn't need to survive a reload.
        vsCore.registerAttachment(
            vsCore.newAttachmentRegistrationBuilder(org.shipwrights.enderkinesis.physics.RodLevitationAttachment::class.java)
                .useTransientSerializer()
                .build()
        )
        // Transient: recoil impulses are queued at fire time and consumed within a tick.
        vsCore.registerAttachment(
            vsCore.newAttachmentRegistrationBuilder(org.shipwrights.enderkinesis.physics.LauncherRecoilAttachment::class.java)
                .useTransientSerializer()
                .build()
        )
        // Saved: the strut block entity can tick after VS2 simulates the lid.
        vsCore.registerAttachment(
            vsCore.newAttachmentRegistrationBuilder(org.shipwrights.enderkinesis.physics.ShulkerStrutDamper::class.java)
                .useJacksonSerializer()
                .build()
        )
        // Saved as a marker, so the body holds still until the entity ticks after a load.
        vsCore.registerAttachment(
            vsCore.newAttachmentRegistrationBuilder(org.shipwrights.enderkinesis.physics.ConstriliarShipController::class.java)
                .useJacksonSerializer()
                .build()
        )
        // Saved: the registry rescan runs only every 40 ticks, so a transient inducer let a loaded ship fall.
        vsCore.registerAttachment(
            vsCore.newAttachmentRegistrationBuilder(org.shipwrights.enderkinesis.physics.MothClothForceInducer::class.java)
                .useJacksonSerializer()
                .build()
        )
        // Saved with the concretion body: VS2's body list is the only concretion record.
        vsCore.registerAttachment(
            vsCore.newAttachmentRegistrationBuilder(org.shipwrights.enderkinesis.body.MundaneConcretionHold::class.java)
                .useJacksonSerializer()
                .build()
        )
        // Saved: a tendril body left by a crash carries it, so the post-load sweep finds and deletes it.
        vsCore.registerAttachment(
            vsCore.newAttachmentRegistrationBuilder(org.shipwrights.enderkinesis.dimension.tendril.YgannTendrilMark::class.java)
                .useJacksonSerializer()
                .build()
        )
        // Transient: the event deletes its bodies when it ends.
        vsCore.registerAttachment(
            vsCore.newAttachmentRegistrationBuilder(org.shipwrights.enderkinesis.dimension.tendril.TendrilBodyDriver::class.java)
                .useTransientSerializer()
                .build()
        )
        // Saved with each link body: VS2's body list is the only Great Chain record.
        vsCore.registerAttachment(
            vsCore.newAttachmentRegistrationBuilder(org.shipwrights.enderkinesis.body.GreatChainLinkHold::class.java)
                .useJacksonSerializer()
                .build()
        )
        org.shipwrights.enderkinesis.body.OrbGravityCanceller.register()
        org.shipwrights.enderkinesis.body.registerBodyUnits()
        org.shipwrights.enderkinesis.physics.BodyForceQueue.register()
        org.shipwrights.enderkinesis.physics.HeldPushes.register()
        org.shipwrights.enderkinesis.physics.BodyBuoyancy.register()
        org.shipwrights.enderkinesis.physics.ConcretionLift.register()
        dev.architectury.event.events.common.LifecycleEvent.SERVER_LEVEL_LOAD.register { level ->
            org.shipwrights.enderkinesis.body.OrbBodyRegistry.rehydrate(level)
        }
        org.shipwrights.enderkinesis.dimension.SselithPendingSpawns.init()
        dev.architectury.event.events.common.PlayerEvent.CHANGE_DIMENSION.register { player, _, _ ->
            org.shipwrights.enderkinesis.body.OrbBodyNetwork.sendFullList(player, player.serverLevel())
        }
        dev.architectury.event.events.common.PlayerEvent.PLAYER_JOIN.register { player ->
            org.shipwrights.enderkinesis.body.OrbBodyNetwork.sendFullList(player, player.serverLevel())
        }
        // A respawn into a different dimension is not a CHANGE_DIMENSION event.
        dev.architectury.event.events.common.PlayerEvent.PLAYER_RESPAWN.register { player, _ ->
            org.shipwrights.enderkinesis.body.OrbBodyNetwork.sendFullList(player, player.serverLevel())
        }

        CreateCompat.init()

        ReloadListenerRegistry.register(PackType.SERVER_DATA, DimensionFilter, id("dimension_filter"))
        ReloadListenerRegistry.register(
            PackType.SERVER_DATA, org.shipwrights.enderkinesis.dimension.WeheloDestinations, id("wehelo_destinations"),
        )
        ReloadListenerRegistry.register(PackType.SERVER_DATA, org.shipwrights.enderkinesis.item.Scraps, id("scraps"))
        ReloadListenerRegistry.register(PackType.SERVER_DATA, org.shipwrights.enderkinesis.block.WohlonStaffRites, id("wohlon_staff_rites"))
        ReloadListenerRegistry.register(PackType.SERVER_DATA, org.shipwrights.enderkinesis.ritual.Rituals, id("rituals"))
        ReloadListenerRegistry.register(PackType.SERVER_DATA, org.shipwrights.enderkinesis.entity.NameEaterTrades, id("name_eater_trades"))
        org.shipwrights.enderkinesis.entity.registerNameEaterRestores()
        org.shipwrights.enderkinesis.entity.registerEatenPlayerNames()
        ReloadListenerRegistry.register(
            PackType.SERVER_DATA, org.shipwrights.enderkinesis.block.InegricRetortRates, id("inegric_retort"),
        )
        ReloadListenerRegistry.register(
            PackType.SERVER_DATA, org.shipwrights.enderkinesis.block.FountainBlessings, id("fountain_blessing"),
        )
        ReloadListenerRegistry.register(PackType.SERVER_DATA, org.shipwrights.enderkinesis.item.RaisingRites, id("raising_rite"))
        ReloadListenerRegistry.register(
            PackType.SERVER_DATA, org.shipwrights.enderkinesis.spell.FluidFreezing, id("fluid_freezing"),
        )

        org.shipwrights.enderkinesis.blockentity.CrystalExplosiveCollisionRouter.register()
        org.shipwrights.enderkinesis.body.OrbCollisionSounds.register()
        org.shipwrights.enderkinesis.entity.ConstriliarImpactSounds.register()
        org.shipwrights.enderkinesis.physics.ConstriliarContacts.register()
        org.shipwrights.enderkinesis.spell.RuneCollisionRouter.register()
        org.shipwrights.enderkinesis.spell.RuneTriggers.init()
        org.shipwrights.enderkinesis.spell.Imbues.init()
        org.shipwrights.enderkinesis.spell.SpellDeaths.init()
        org.shipwrights.enderkinesis.spell.BeamManager.init()
        org.shipwrights.enderkinesis.spell.DarkZones.init()
        org.shipwrights.enderkinesis.spell.BloodPacts.init()
        org.shipwrights.enderkinesis.spell.FrozenBodies.init()
        org.shipwrights.enderkinesis.spell.GasField.init()
        org.shipwrights.enderkinesis.spell.GasJets.init()
        org.shipwrights.enderkinesis.spell.Absence.init()
        org.shipwrights.enderkinesis.effect.BloodSurgeFades.init()
        org.shipwrights.enderkinesis.spell.SpellHolds.init()
        org.shipwrights.enderkinesis.spell.AbyssalPockets.init()
        org.shipwrights.enderkinesis.spell.SpellNetwork.init()
        org.shipwrights.enderkinesis.spell.ElementalEnvironment.init()
        org.shipwrights.enderkinesis.item.MundaneIncubation.init()
        org.shipwrights.enderkinesis.item.initAntleredCrown()
        org.shipwrights.enderkinesis.spell.SelfCasts.init()
        org.shipwrights.enderkinesis.block.HeartOfTheWildManager.init()
        org.shipwrights.enderkinesis.block.WohlonnogondoniaPortalManager.init()
        org.shipwrights.enderkinesis.dimension.SselithMothSpawner.init()
        org.shipwrights.enderkinesis.dimension.MothClothShipRegistry.init()
        org.shipwrights.enderkinesis.dimension.SselithBlockTracker.init()
        org.shipwrights.enderkinesis.remnant.IrreverentRemnantManager.init()
        org.shipwrights.enderkinesis.block.WohlonnogondoniaSpreader.init()
        org.shipwrights.enderkinesis.block.BindingRootsMerger.init()
        org.shipwrights.enderkinesis.vine.registerWoggakVineEvents()
        org.shipwrights.enderkinesis.block.WohlonnogondoniaTreeGrower.init()
        org.shipwrights.enderkinesis.block.WohlonnogondoniaWorldRootGrower.init()
        org.shipwrights.enderkinesis.block.WohlonRollingWaters.init()
        org.shipwrights.enderkinesis.block.WohlonReachingRoot.init()
        org.shipwrights.enderkinesis.util.ShipMoves.init()
        org.shipwrights.enderkinesis.util.ShipDeletes.init()
        org.shipwrights.enderkinesis.teleport.DimensionJumps.init()
        org.shipwrights.enderkinesis.body.MundaneConcretions.init()
        org.shipwrights.enderkinesis.body.GreatChains.init()
        org.shipwrights.enderkinesis.physics.WindGales.init()
        org.shipwrights.enderkinesis.worldgen.YgannAnchorShipifyProcessor.init()
        org.shipwrights.enderkinesis.worldgen.fragment.YgannFragments.init()
        org.shipwrights.enderkinesis.worldgen.RoamingEndShipShipifyProcessor.init()
        org.shipwrights.enderkinesis.util.ServerTicks.init()
        org.shipwrights.enderkinesis.util.RetiredJoints.init()
        // Before the other death redirects, so a death in a pocket always returns the player.
        org.shipwrights.enderkinesis.dimension.WeheloPocket.init()
        org.shipwrights.enderkinesis.entity.WikLakDeathRedirect.init()
        org.shipwrights.enderkinesis.item.WeheloBlade.init()
        org.shipwrights.enderkinesis.entity.WohlonAnimalConversion.init()
        org.shipwrights.enderkinesis.item.GamylanCageManager.init()

        YgannAbyssGuard.init()
        YgannAbyssBlockSweeper.init()
        YgannAbyssVoidFade.init()
        org.shipwrights.enderkinesis.entity.registerToxicThorns()
        org.shipwrights.enderkinesis.entity.registerVoidDrakeDimensionFollow()
        YgannMadnessOnExit.init()
        YgannMadnessBehavior.init()
        YgannMadnessVisible.init()
        org.shipwrights.enderkinesis.dimension.WohlonDeathWisp.init()
        org.shipwrights.enderkinesis.ritual.Rituals.init()
        org.shipwrights.enderkinesis.broomstick.BroomstickCircles.init()
        org.shipwrights.enderkinesis.broomstick.BroomstickShips.init()

        SselithVoidWrap.init()
        org.shipwrights.enderkinesis.dimension.SselithParallel.init()
        org.shipwrights.enderkinesis.command.SselithCommands.init()
        org.shipwrights.enderkinesis.command.ElementCommands.init()
        org.shipwrights.enderkinesis.command.registerNameEaterCommand()
        org.shipwrights.enderkinesis.command.YgannSeaEventCommand.init()
        org.shipwrights.enderkinesis.command.registerYgannMadnessCommand()
        org.shipwrights.enderkinesis.dimension.YgannSeaEventServer.init()
        org.shipwrights.enderkinesis.dimension.tendril.YgannTendrilRise.init()
        org.shipwrights.enderkinesis.command.GreatChainLinksCommand.init()
        org.shipwrights.enderkinesis.block.ScribesDeskNetwork.init()
        org.shipwrights.enderkinesis.block.QuiescentCradleNetwork.init()
        org.shipwrights.enderkinesis.item.SatchelOfShelvingNetwork.init()
        SselithMadness.init()
        org.shipwrights.enderkinesis.possession.Possession.init()
        SselithRepertoryChunkGenerator.init()
        SselithMadnessTomeSummon.init()
        SselithChatTeleport.init()
        org.shipwrights.enderkinesis.sselith.SselithEclipse.init()

        org.shipwrights.enderkinesis.dimension.SureibjinExit.init()

        org.shipwrights.enderkinesis.dimension.SureibjinBlockGuard.init()
        // Must register after SselithChatTeleport so the teleport phrase is detected
        // before this suppresses and re-broadcasts the corrupted line.
        SselithMadnessChat.init()

        WyllandTomeManager.init()
        WyllandTomeNetwork.init()
        org.shipwrights.enderkinesis.item.DensityNetwork.init()
        org.shipwrights.enderkinesis.item.DensityManager.init()
        org.shipwrights.enderkinesis.physics.LatticeInducerSweep.init()
        org.shipwrights.enderkinesis.item.ScalesNetwork.init()
        org.shipwrights.enderkinesis.item.FusionManager.init()
        org.shipwrights.enderkinesis.item.CommandNetwork.init()
        org.shipwrights.enderkinesis.item.VanillaCommandables.init()
        org.shipwrights.enderkinesis.dimension.YgannBarnacleSpreader.init()
        org.shipwrights.enderkinesis.dimension.VoidDrakeSpawner.init()
        org.shipwrights.enderkinesis.entity.VoidDrakeCommands.init()
        org.shipwrights.enderkinesis.block.GuardianSpikeOuterBlock.registerEvents()
        org.shipwrights.enderkinesis.block.GuardianSpikeImpaler.init()
        org.shipwrights.enderkinesis.barnacle.YgannBarnacleLimbNetwork.init()
        org.shipwrights.enderkinesis.dimension.YgannDiscoveries.init()
        org.shipwrights.enderkinesis.item.StaffOfCommandItem.initEvents()
        org.shipwrights.enderkinesis.item.SilverpointItem.initEvents()
        org.shipwrights.enderkinesis.item.SilverpointNetwork.init()
        org.shipwrights.enderkinesis.construction.PlanNetwork.init()
        org.shipwrights.enderkinesis.construction.DraftingTableNetwork.init()
        org.shipwrights.enderkinesis.construction.BuildJobs.init()
        org.shipwrights.enderkinesis.item.GrandStaffRaising.init()
        org.shipwrights.enderkinesis.item.ShipCloakingTracker.init()
        org.shipwrights.enderkinesis.item.SunderingManager.init()
        registerSessionCleanup()
        org.shipwrights.enderkinesis.item.RodOfLevitationManager.init()
        org.shipwrights.enderkinesis.item.ScryingClientNetwork.init()
        org.shipwrights.enderkinesis.scrying.ScryingSessionManager.init()

        org.shipwrights.enderkinesis.item.CrepusculiteCharmManager.init()

        org.shipwrights.enderkinesis.block.AncriteEye.init()

        org.shipwrights.enderkinesis.item.ScrollOfUnravelling.init()
        org.shipwrights.enderkinesis.util.SculkSpread.init()

        TomeOfSignalItem.registerBeamPalette()
        TomeOfBindingItem.registerBeamPalette()
        TomeOfChainingItem.registerBeamPalette()
        TomeOfElasticityItem.registerBeamPalette()
        TomeOfTransportationItem.registerBeamPalette()
        TomeOfVacuumItem.registerBeamPalette()
        TomeOfPullingItem.registerBeamPalette()
        TomeOfPushingItem.registerBeamPalette()
        TomeOfHingingItem.registerBeamPalette()
        TomeOfDisintegrationItem.registerBeamPalette()
        TomeOfVentriloquismItem.registerBeamPalette()
        TomeOfSpringItem.registerBeamPalette()
        TomeOfCouplingItem.registerBeamPalette()
    }

    /** Vanilla builds `validBlocks` once as an immutable set, so swap in a copy with [block] added. */
    private fun augmentValidBlocks(type: BlockEntityType<*>, block: net.minecraft.world.level.block.Block) {
        val accessor = type as org.shipwrights.enderkinesis.mixin.BlockEntityTypeValidBlocksAccessor
        val merged: MutableSet<net.minecraft.world.level.block.Block> = HashSet(accessor.validBlocks)
        merged.add(block)
        accessor.validBlocks = java.util.Collections.unmodifiableSet(merged)
    }

    /** In singleplayer the JVM lives across worlds, and VS2 ship ids start again in each save. */
    private fun registerSessionCleanup() {
        dev.architectury.event.events.common.LifecycleEvent.SERVER_STOPPING.register { server ->
            org.shipwrights.enderkinesis.blockentity.EnderAstrolabeBlockEntity.restoreFrozenRiders(server)
        }
        dev.architectury.event.events.common.LifecycleEvent.SERVER_STOPPED.register { _ ->
            org.shipwrights.enderkinesis.item.GamylanCageManager.clearSession()
            org.shipwrights.enderkinesis.util.SculkSpread.clearSession()
            org.shipwrights.enderkinesis.blockentity.CrystalExplosiveCollisionRouter.clearSession()
            org.shipwrights.enderkinesis.body.OrbCollisionSounds.clearSession()
            org.shipwrights.enderkinesis.entity.ConstriliarImpactSounds.clearSession()
            org.shipwrights.enderkinesis.spell.RuneCollisionRouter.clearSession()
            org.shipwrights.enderkinesis.blockentity.EyeroscopeBlockEntity.clearSession()
            org.shipwrights.enderkinesis.item.RodOfLevitationManager.clearSession()
            org.shipwrights.enderkinesis.physics.BodyForceQueue.clearSession()
            org.shipwrights.enderkinesis.physics.HeldPushes.clearSession()
            org.shipwrights.enderkinesis.physics.BodyBuoyancy.clearSession()
            org.shipwrights.enderkinesis.physics.ConcretionLift.clearSession()
            org.shipwrights.enderkinesis.body.MundaneConcretions.clearSession()
            org.shipwrights.enderkinesis.teleport.DimensionJumps.clearSession()
            org.shipwrights.enderkinesis.util.RetiredJoints.clearSession()
            org.shipwrights.enderkinesis.body.GreatChains.clearSession()
            org.shipwrights.enderkinesis.worldgen.fragment.YgannFragments.clearSession()
            org.shipwrights.enderkinesis.item.CrepusculiteCharmManager.clearSession()
            org.shipwrights.enderkinesis.item.ScalesManager.clearSession()
            org.shipwrights.enderkinesis.dimension.MothClothShipRegistry.clearSession()
            org.shipwrights.enderkinesis.item.VentriloquismNetwork.clearSession()
            org.shipwrights.enderkinesis.spell.signature.Signatures.clearSession()
            org.shipwrights.enderkinesis.spell.signature.LinkSignatures.VampiresBallroom.clearSession()
            org.shipwrights.enderkinesis.physics.LatticeRegistry.dropLevels(clientSide = false)
            org.shipwrights.enderkinesis.physics.LatticeOcean.dropLevels(clientSide = false)
            org.shipwrights.enderkinesis.blockentity.OrbOfLinkingClientRegistry.dropLevels(clientSide = false)
        }
    }
}
