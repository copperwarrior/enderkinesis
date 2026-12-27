package org.shipwrights.enderkinesis.compat.kelvin

import com.mojang.logging.LogUtils
import dev.architectury.platform.Platform
import net.minecraft.core.BlockPos
import net.minecraft.world.level.block.state.BlockBehaviour
import net.minecraft.world.level.block.state.BlockState
import org.shipwrights.enderkinesis.block.GasVentBlock
import org.shipwrights.enderkinesis.blockentity.GasVentBlockEntity

/** The only entry to the Kelvin bridge. No Kelvin type appears here, so this class loads without Kelvin. */
object KelvinCompat {

    private val LOG = LogUtils.getLogger()

    /** True when Kelvin is present and has the API generation of 2026-11-23 or later. */
    val ACTIVE: Boolean by lazy {
        if (!Platform.isModLoaded("kelvin")) return@lazy false
        // Older Kelvin builds return Unit from GasTypeRegistry.register; the call then fails to link.
        try {
            KelvinBridge.start()
            true
        } catch (e: LinkageError) {
            LOG.warn("[EK] Kelvin is present, but its API is older than this bridge needs; the Gas Vent stays plain ({}).", e.toString())
            false
        }
    }

    /** Registers the gas types early: on Forge they must queue before the Kelvin registry event. */
    fun init() {
        if (ACTIVE) LOG.info("[EK] Kelvin bridge active.")
    }

    fun ventBlock(properties: BlockBehaviour.Properties): GasVentBlock =
        if (ACTIVE) KelvinBridge.ventBlock(properties) else GasVentBlock(properties)

    fun ventBlockEntity(pos: BlockPos, state: BlockState): GasVentBlockEntity =
        if (ACTIVE) KelvinBridge.ventBlockEntity(pos, state) else GasVentBlockEntity(pos, state)
}
