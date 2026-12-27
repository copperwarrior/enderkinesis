package org.shipwrights.enderkinesis.block

import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.server.level.ServerLevel
import net.minecraft.sounds.SoundSource
import net.minecraft.world.item.context.BlockPlaceContext
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.DirectionalBlock
import net.minecraft.world.level.block.EntityBlock
import net.minecraft.world.level.block.Mirror
import net.minecraft.world.level.block.Rotation
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.block.entity.BlockEntityTicker
import net.minecraft.world.level.block.entity.BlockEntityType
import net.minecraft.world.level.block.state.BlockBehaviour
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.block.state.StateDefinition
import net.minecraft.world.level.block.state.properties.BlockStateProperties
import org.shipwrights.enderkinesis.blockentity.GasVentBlockEntity
import org.shipwrights.enderkinesis.registry.EKBlockEntities
import org.shipwrights.enderkinesis.registry.EKSounds
import org.shipwrights.enderkinesis.spell.GasField
import org.shipwrights.enderkinesis.spell.GasJets
import org.shipwrights.enderkinesis.spell.GasKind
import org.shipwrights.enderkinesis.spell.voxelsLoaded
import org.valkyrienskies.mod.common.isBlockInShipyard
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.mod.common.getShipManagingPos

/** Pulls gas of every kind in from the back face and pushes it out of the front face ([BlockStateProperties.FACING], toward the placer). The redstone signal sets the strength, 0 to 15; it never reverses. */
open class GasVentBlock(properties: BlockBehaviour.Properties) : DirectionalBlock(properties), EntityBlock {

    init {
        registerDefaultState(
            stateDefinition.any()
                .setValue(BlockStateProperties.FACING, Direction.NORTH)
                .setValue(BlockStateProperties.POWER, 0),
        )
    }

    override fun createBlockStateDefinition(builder: StateDefinition.Builder<Block, BlockState>) {
        builder.add(BlockStateProperties.FACING, BlockStateProperties.POWER)
    }

    @Suppress("OVERRIDE_DEPRECATION") // Forced by vanilla 1.20.1.
    override fun rotate(state: BlockState, rotation: Rotation): BlockState = state.rotateFacing(rotation)

    @Suppress("OVERRIDE_DEPRECATION") // Forced by vanilla 1.20.1.
    override fun mirror(state: BlockState, mirror: Mirror): BlockState = state.mirrorFacing(mirror)

    override fun getStateForPlacement(context: BlockPlaceContext): BlockState = defaultBlockState()
        .setValue(BlockStateProperties.FACING, context.nearestLookingDirection.opposite)
        .setValue(BlockStateProperties.POWER, context.level.getBestNeighborSignal(context.clickedPos))

    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION") // Forced by vanilla 1.20.1.
    override fun neighborChanged(state: BlockState, level: Level, pos: BlockPos, block: Block, fromPos: BlockPos, moving: Boolean) {
        if (level.isClientSide) return
        val power = level.getBestNeighborSignal(pos)
        if (power != state.getValue(BlockStateProperties.POWER)) {
            level.setBlock(pos, state.setValue(BlockStateProperties.POWER, power), Block.UPDATE_ALL)
        }
    }

    override fun newBlockEntity(pos: BlockPos, state: BlockState): BlockEntity = GasVentBlockEntity(pos, state)

    override fun <T : BlockEntity> getTicker(level: Level, state: BlockState, type: BlockEntityType<T>): BlockEntityTicker<T>? {
        if (level.isClientSide || type != EKBlockEntities.GAS_VENT.get()) return null
        return BlockEntityTicker { lvl, pos, st, be -> tickVent(lvl as ServerLevel, pos, st, be as GasVentBlockEntity) }
    }

    protected open fun tickVent(level: ServerLevel, pos: BlockPos, state: BlockState, vent: GasVentBlockEntity) {
        val strength = strength(level, pos, state)
        if (strength <= 0f) return
        pass(level, pos, state.getValue(BlockStateProperties.FACING), strength, shipScale(level, pos), vent)
    }

    /**
     * The share of the gas the vent may move this tick, 0 to 1: the redstone signal, throttled by the gas ahead. 0 while
     * the signal is 0 or the vent's ship has not loaded its voxels.
     */
    @OptIn(VsBeta::class)
    protected fun strength(level: ServerLevel, pos: BlockPos, state: BlockState): Float {
        val power = state.getValue(BlockStateProperties.POWER)
        if (power <= 0) return 0f
        val ship = if (level.isBlockInShipyard(pos)) level.getShipManagingPos(pos) else null
        if (ship != null && !ship.voxelsLoaded()) return 0f
        // Gas ahead that nears the cap of 2 throttles the drain and the jet, so a chain of vents balances.
        return power / MAX_POWER * GasField.ventThrottle(level, pos, state.getValue(BlockStateProperties.FACING))
    }

    protected fun shipScale(level: ServerLevel, pos: BlockPos): Double =
        (if (level.isBlockInShipyard(pos)) level.getShipManagingPos(pos) else null)?.transform?.shipToWorldScaling?.x() ?: 1.0

    @Suppress("LongParameterList") // The vent, its tick state and its block entity.
    private fun pass(level: ServerLevel, pos: BlockPos, front: Direction, strength: Float, s: Double, vent: GasVentBlockEntity) {
        val recoil = GasField.vent(level, pos, front, strength, jetId(pos))
        if (GasField.ventMass(GasKind.DRAKE_BREATH) > 0f) breathIntake(level, pos, vent)
        for (kind in GasKind.entries) drained[kind.ordinal] = GasField.ventMass(kind)
        feedJets(level, pos, front, strength, recoil, s, drained)
    }

    /**
     * One jet for each kind in [masses] (cell units, by ordinal), from the middle of the front face, in the frame of the
     * vent. [recoil] is the recoil in newtons at ship scale 1.
     */
    @Suppress("LongParameterList") // The vent, its tick state and the drained gas.
    protected fun feedJets(level: ServerLevel, pos: BlockPos, front: Direction, strength: Float, recoil: Float, s: Double, masses: FloatArray) {
        // Gas mass and speed scale with the ship scale s, so the recoil goes with s cubed.
        val thrust = minOf(recoil.toDouble(), MAX_THRUST_NEWTONS) * s * s * s
        var total = 0f
        for (kind in GasKind.entries) total += masses[kind.ordinal]
        for (kind in GasKind.entries) {
            val mass = masses[kind.ordinal]
            // A jet at its parcel cap drains nothing, but it still sends what it holds.
            if (mass <= 0f && !GasJets.hasBudget(level, jetId(pos), kind)) continue
            // The parcels carry the recoil: the ship of the vent gets it only for the gas that leaves the ship (GasJetSim).
            holdJet(level, pos, front, kind, strength, mass, if (total > 0f) thrust * mass / total else 0.0)
        }
    }

    /** Adds [mass] to the budget of the vent's jet of [kind]; the jet takes [thrust] until the next hold. */
    @Suppress("LongParameterList") // The vent, its tick state and one jet.
    private fun holdJet(level: ServerLevel, pos: BlockPos, front: Direction, kind: GasKind, strength: Float, mass: Float, thrust: Double) {
        val frame = if (level.isBlockInShipyard(pos)) level.getShipManagingPos(pos)?.id ?: 0L else 0L
        GasJets.hold(
            level, jetId(pos), kind, frame,
            pos.x + 0.5 + front.stepX * JET_START, pos.y + 0.5 + front.stepY * JET_START, pos.z + 0.5 + front.stepZ * JET_START,
            front.stepX.toDouble(), front.stepY.toDouble(), front.stepZ.toDouble(), strength, mass, thrust,
            intake = pos.relative(front.opposite),
        )
    }

    protected fun jetId(pos: BlockPos): Long = pos.asLong()

    /** One intake sound when the vent starts to take Drake Breath, not one for each feed of a sack or a drake. */
    protected fun breathIntake(level: ServerLevel, pos: BlockPos, vent: GasVentBlockEntity) {
        val time = level.gameTime
        if (time - vent.lastBreathIntake >= INTAKE_QUIET_TICKS) {
            level.playSound(null, pos, EKSounds.DRAKE_BREATH_VENT_INTAKE.get(), SoundSource.BLOCKS, 1f, 1f)
        }
        vent.lastBreathIntake = time
    }

    /**
     * How much of [give] a Hrass Sack can put in the intake now: none while the vent cannot drain, and never more than
     * one feed waits there, so the vent sends all of it.
     */
    open fun intakeRoom(level: ServerLevel, pos: BlockPos, state: BlockState, kind: GasKind, give: Float): Float {
        if (strength(level, pos, state) <= 0f) return 0f
        val waiting = GasField.amount(level, inputPos(state, pos), kind)
        return minOf(give - waiting, GasJets.intakeRoom(level, jetId(pos), kind, give)).coerceAtLeast(0f)
    }

    /** Takes [give] of [kind] from a Hrass Sack or a drake, after [intakeRoom]. Returns what the vent took. */
    open fun feed(level: ServerLevel, pos: BlockPos, state: BlockState, kind: GasKind, give: Float): Float =
        GasField.add(level, inputPos(state, pos), give, kind)

    /** The cell the gas enters from, in the frame of the vent. */
    fun inputPos(state: BlockState, pos: BlockPos): BlockPos = pos.relative(state.getValue(BlockStateProperties.FACING).opposite)

    /** Where a feed aims, in the frame of the vent: the input cell, or the vent itself when its input is a duct. */
    open fun feedPos(level: ServerLevel, state: BlockState, pos: BlockPos): BlockPos = inputPos(state, pos)

    // Server thread only. Scratch for pass.
    private val drained = FloatArray(GasKind.entries.size)

    private companion object {
        const val MAX_POWER = 15f
        const val JET_START = 0.6
        const val INTAKE_QUIET_TICKS = 20L
        // Recoil cap of one vent at ship scale 1; it scales with s cubed like the rest of the recoil.
        const val MAX_THRUST_NEWTONS = 200_000.0
    }
}
