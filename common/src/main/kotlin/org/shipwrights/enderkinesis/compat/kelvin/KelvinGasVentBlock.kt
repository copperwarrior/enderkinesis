package org.shipwrights.enderkinesis.compat.kelvin

import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.BlockGetter
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.block.state.BlockBehaviour
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.block.state.properties.BlockStateProperties
import org.joml.Vector3d
import org.shipwrights.enderkinesis.block.GasVentBlock
import org.shipwrights.enderkinesis.blockentity.GasVentBlockEntity
import org.shipwrights.enderkinesis.spell.GasField
import org.shipwrights.enderkinesis.spell.GasFreeParcels
import org.shipwrights.enderkinesis.spell.GasJets
import org.shipwrights.enderkinesis.spell.GasKind
import org.valkyrienskies.kelvin.api.DuctNetwork
import org.valkyrienskies.kelvin.api.DuctNode
import org.valkyrienskies.kelvin.api.DuctNodePos
import org.valkyrienskies.kelvin.util.INodeBlock
import org.valkyrienskies.mod.common.getShipManagingPos
import java.util.concurrent.ThreadLocalRandom

/**
 * The Gas Vent as one Kelvin node. A duct on the back face feeds the jet; a duct on the front face takes what the vent
 * pulls in. Every transfer reads the node mass before and after, and moves exactly that change on the field side.
 */
internal class KelvinGasVentBlock(properties: BlockBehaviour.Properties) : GasVentBlock(properties), INodeBlock {

    override fun newBlockEntity(pos: BlockPos, state: BlockState): BlockEntity = KelvinGasVentBlockEntity(pos, state)

    override fun createNode(pos: DuctNodePos): DuctNode = KelvinVentNode(pos, ThreadLocalRandom.current().nextLong())

    override fun canConnectTo(self: BlockPos, other: BlockPos, direction: Direction, level: BlockGetter): Boolean {
        val state = level.getBlockState(self)
        if (state.block !== this) return false
        val front = state.getValue(BlockStateProperties.FACING)
        return when (direction) {
            front.opposite -> true
            // No pump between two ducts (user decision): a front duct joins only while no node block is behind.
            front -> level.getBlockState(self.relative(front.opposite)).block !is INodeBlock
            else -> false
        }
    }

    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION") // Forced by vanilla 1.20.1.
    override fun onPlace(state: BlockState, level: Level, pos: BlockPos, oldState: BlockState, isMoving: Boolean) {
        super.onPlace(state, level, pos, oldState, isMoving)
        if (!level.isClientSide && serverKelvin() != null) nodePlace(state, level, pos, oldState, isMoving)
    }

    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION") // Forced by vanilla 1.20.1.
    override fun onRemove(state: BlockState, level: Level, pos: BlockPos, newState: BlockState, isMoving: Boolean) {
        if (level is ServerLevel && !state.`is`(newState.block)) {
            // VS2 and contraptions take the block entity away first; its NBT then carries the node gas to the new place.
            val vent = level.getBlockEntity(pos) as? KelvinGasVentBlockEntity
            if (vent != null) dumpNode(level, pos, vent)
            if (serverKelvin() != null) nodeRemove(state, level, pos, newState, isMoving)
        }
        super.onRemove(state, level, pos, newState, isMoving)
    }

    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION") // Forced by vanilla 1.20.1.
    override fun neighborChanged(state: BlockState, level: Level, pos: BlockPos, block: Block, fromPos: BlockPos, moving: Boolean) {
        super.neighborChanged(state, level, pos, block, fromPos, moving)
        if (level.isClientSide) return
        val front = state.getValue(BlockStateProperties.FACING)
        // A duct ahead checks canConnectTo again when the back neighbour changes.
        if (fromPos == pos.relative(front.opposite)) level.neighborChanged(pos.relative(front), this, pos)
    }

    override fun tickVent(level: ServerLevel, pos: BlockPos, state: BlockState, vent: GasVentBlockEntity) {
        val be = vent as? KelvinGasVentBlockEntity ?: return super.tickVent(level, pos, state, vent)
        be.ensureNode(level)
        val kelvin = serverKelvin() ?: return super.tickVent(level, pos, state, vent)
        val front = state.getValue(BlockStateProperties.FACING)
        when (be.mode(kelvin, front)) {
            VentMode.FIELD -> super.tickVent(level, pos, state, vent)
            VentMode.DUCT_TO_FIELD -> ductToField(level, pos, state, be, kelvin)
            VentMode.FIELD_TO_DUCT -> fieldToDuct(level, pos, state, be, kelvin)
        }
        // A feed that no duct pass sent goes back to the air at the vent.
        for (kind in GasKind.entries) {
            returnGas(level, pos, be.fed[kind.ordinal], kind)
            be.fed[kind.ordinal] = 0f
        }
    }

    private fun ductToField(level: ServerLevel, pos: BlockPos, state: BlockState, be: KelvinGasVentBlockEntity, kelvin: DuctNetwork<ServerLevel>) {
        val strength = strength(level, pos, state)
        if (strength <= 0f) return
        val s = shipScale(level, pos)
        val at = be.getDuctNodePosition()
        var total = 0f
        for (kind in GasKind.entries) {
            val i = kind.ordinal
            be.moved[i] = be.fed[i]
            be.fed[i] = 0f
            val have = kind.kgToAmount(kelvin.getGasMassAt(at)[KelvinGases.of(kind)] ?: 0.0, s).toFloat()
            val want = if (have > DUST) GasJets.intakeRoom(level, jetId(pos), kind, have * strength) else 0f
            if (want > DUST) be.moved[i] += take(kelvin, at, kind, want, s)
            total += be.moved[i]
        }
        ventForeign(kelvin, at, be)
        if (be.moved[GasKind.DRAKE_BREATH.ordinal] > 0f) breathIntake(level, pos, be)
        feedJets(level, pos, state.getValue(BlockStateProperties.FACING), strength, GasField.ventRecoil(total, strength), s, be.moved)
    }

    /** Gas of other mods has no field kind, so the vent lets it out to the air, as a Clockwork exhaust does (user decision). */
    private fun ventForeign(kelvin: DuctNetwork<ServerLevel>, at: DuctNodePos, be: KelvinGasVentBlockEntity) {
        val gases = kelvin.getGasMassAt(at)
        if (gases.isEmpty()) return
        be.foreign.clear()
        for (gas in gases.keys) if (KelvinGases.kindOf(gas) == null) be.foreign.add(gas)
        for (gas in be.foreign) {
            val kg = kelvin.getGasMassAt(at)[gas] ?: 0.0
            // Kelvin refuses a removal its node energy cannot pay for; the gas then waits for the next tick.
            if (kg > 0.0 && !kelvin.removeGas(at, gas, kg)) return
        }
    }

    private fun fieldToDuct(level: ServerLevel, pos: BlockPos, state: BlockState, be: KelvinGasVentBlockEntity, kelvin: DuctNetwork<ServerLevel>) {
        val strength = strength(level, pos, state)
        if (strength <= 0f) return
        val s = shipScale(level, pos)
        val at = be.getDuctNodePosition()
        var room = room(kelvin, at, s)
        // A full network stops the intake; the gas stays in the field.
        if (room <= DUST) return
        // The vent drains the field as before; the recoil is unused, as no jet leaves.
        GasField.vent(level, pos, state.getValue(BlockStateProperties.FACING), strength, jetId(pos))
        val input = inputPos(state, pos)
        for (kind in GasKind.entries) {
            val drained = GasField.ventMass(kind)
            if (drained <= 0f) continue
            val put = put(kelvin, at, kind, minOf(drained, room), s)
            room -= put
            returnGas(level, input, drained - put, kind)
        }
        if (GasField.ventMass(GasKind.DRAKE_BREATH) > 0f) breathIntake(level, pos, be)
    }

    override fun intakeRoom(level: ServerLevel, pos: BlockPos, state: BlockState, kind: GasKind, give: Float): Float {
        val be = level.getBlockEntity(pos) as? KelvinGasVentBlockEntity ?: return super.intakeRoom(level, pos, state, kind, give)
        val kelvin = serverKelvin() ?: return super.intakeRoom(level, pos, state, kind, give)
        return when (be.mode(kelvin, state.getValue(BlockStateProperties.FACING))) {
            VentMode.FIELD -> super.intakeRoom(level, pos, state, kind, give)
            VentMode.DUCT_TO_FIELD ->
                if (strength(level, pos, state) <= 0f) 0f
                else (GasJets.intakeRoom(level, jetId(pos), kind, give) - be.fed[kind.ordinal]).coerceAtLeast(0f)
            VentMode.FIELD_TO_DUCT ->
                if (strength(level, pos, state) <= 0f) 0f
                else minOf(give, room(kelvin, be.getDuctNodePosition(), shipScale(level, pos))).coerceAtLeast(0f)
        }
    }

    /** A duct-fed vent sends a feed straight out as its jet; a vent that fills a duct puts the feed into the duct (user decision). */
    override fun feed(level: ServerLevel, pos: BlockPos, state: BlockState, kind: GasKind, give: Float): Float {
        if (give <= 0f) return 0f
        val be = level.getBlockEntity(pos) as? KelvinGasVentBlockEntity ?: return super.feed(level, pos, state, kind, give)
        val kelvin = serverKelvin() ?: return super.feed(level, pos, state, kind, give)
        return when (be.mode(kelvin, state.getValue(BlockStateProperties.FACING))) {
            VentMode.FIELD -> super.feed(level, pos, state, kind, give)
            VentMode.DUCT_TO_FIELD -> {
                be.fed[kind.ordinal] += give
                give
            }
            VentMode.FIELD_TO_DUCT -> put(kelvin, be.getDuctNodePosition(), kind, give, shipScale(level, pos))
        }
    }

    override fun feedPos(level: ServerLevel, state: BlockState, pos: BlockPos): BlockPos {
        val be = level.getBlockEntity(pos) as? KelvinGasVentBlockEntity ?: return inputPos(state, pos)
        val kelvin = serverKelvin() ?: return inputPos(state, pos)
        val front = state.getValue(BlockStateProperties.FACING)
        return if (be.mode(kelvin, front) == VentMode.DUCT_TO_FIELD) pos else inputPos(state, pos)
    }

    /** Puts the node gas of our kinds, and any feed not yet sent, back into the field at the vent. */
    private fun dumpNode(level: ServerLevel, pos: BlockPos, be: KelvinGasVentBlockEntity) {
        val s = shipScale(level, pos)
        val kelvin = serverKelvin()
        for (kind in GasKind.entries) {
            val kg = kelvin?.getGasMassAt(be.getDuctNodePosition())?.get(KelvinGases.of(kind)) ?: 0.0
            returnGas(level, pos, kind.kgToAmount(kg, s).toFloat() + be.fed[kind.ordinal], kind)
            be.fed[kind.ordinal] = 0f
        }
    }

    /** Removes [amount] cell units of [kind] from the node. Returns the cell units that the node really lost. */
    private fun take(kelvin: DuctNetwork<ServerLevel>, at: DuctNodePos, kind: GasKind, amount: Float, s: Double): Float {
        val gas = KelvinGases.of(kind)
        val before = kelvin.getGasMassAt(at)[gas] ?: 0.0
        if (!kelvin.removeGas(at, gas, kind.amountToKg(amount.toDouble(), s))) return 0f
        val after = kelvin.getGasMassAt(at)[gas] ?: 0.0
        return kind.kgToAmount(before - after, s).toFloat().coerceAtLeast(0f)
    }

    /** Adds [amount] cell units of [kind] to the node at 273.15 K. Returns the cell units that the node really gained. */
    private fun put(kelvin: DuctNetwork<ServerLevel>, at: DuctNodePos, kind: GasKind, amount: Float, s: Double): Float {
        if (amount <= DUST) return 0f
        val gas = KelvinGases.of(kind)
        val before = kelvin.getGasMassAt(at)[gas] ?: 0.0
        if (!kelvin.addGasAtTemperature(at, gas, kind.amountToKg(amount.toDouble(), s), FIELD_TEMPERATURE_K)) return 0f
        val after = kelvin.getGasMassAt(at)[gas] ?: 0.0
        return kind.kgToAmount(after - before, s).toFloat().coerceIn(0f, amount)
    }

    /** Cell units the node can take before it reaches the field cap of 2 atm. */
    private fun room(kelvin: DuctNetwork<ServerLevel>, at: DuctNodePos, s: Double): Float =
        roomAmount(kelvin.getPressureAt(at), GasField.MAX_AMOUNT * ONE_ATMOSPHERE_PA, KelvinVentNode.NODE_VOLUME, s).toFloat()

    private companion object {
        /** As GasField.spill: smaller rests of the Float field are dropped. */
        const val DUST = 1.0e-6f
    }
}

/**
 * Puts [amount] cell units of [kind] into the field nearest [pos] (world or shipyard), and what finds no room there into
 * a free parcel, so no gas is lost.
 */
internal fun returnGas(level: ServerLevel, pos: BlockPos, amount: Float, kind: GasKind) {
    if (amount <= 0f) return
    val left = GasField.forceDeposit(level, pos, amount, kind)
    if (left <= 0f) return
    val world = Vector3d(pos.x + 0.5, pos.y + 0.5, pos.z + 0.5)
    val ship = level.getShipManagingPos(pos)
    ship?.transform?.shipToWorld?.transformPosition(world)
    val s = ship?.transform?.shipToWorldScaling?.x() ?: 1.0
    GasFreeParcels.release(level, kind, world.x, world.y, world.z, 0.0, 0.0, 0.0, (left * s * s * s).toFloat(), 1.0)
}
