package org.shipwrights.enderkinesis.util

import com.mojang.logging.LogUtils
import net.minecraft.server.MinecraftServer
import org.shipwrights.enderkinesis.block.HeartOfTheWildManager
import org.shipwrights.enderkinesis.blockentity.EyeroscopeBlockEntity
import org.shipwrights.enderkinesis.body.BodyUnitShipDeletes
import org.shipwrights.enderkinesis.dimension.MothClothShipRegistry
import org.shipwrights.enderkinesis.dimension.YgannDiscoveries
import org.shipwrights.enderkinesis.item.DensityManager
import org.shipwrights.enderkinesis.item.RodOfLevitationManager
import org.shipwrights.enderkinesis.worldgen.fragment.YgannFragments
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.ships.ServerShip
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.api.vsApi
import org.valkyrienskies.mod.common.ValkyrienSkiesMod

/** A manager that keeps data by ship id. Do not delete a ship from here. */
fun interface ShipDeleteListener {
    fun onShipDeleted(server: MinecraftServer, ship: ServerShip)
}

/**
 * Tells our indexes that VS2 deletes a ship, loaded or not. A dimension jump and a stored broomstick delete no ship.
 * A weld runs the [ShipMoves] managers before its delete, so data that follows the blocks is already out.
 */
@OptIn(GameTickOnly::class, VsBeta::class)
object ShipDeletes {
    private val LOG = LogUtils.getLogger()

    // Lazy: mod init must not load the block entity class before the registries.
    private val listeners: List<ShipDeleteListener> by lazy {
        listOf(
            HeartOfTheWildManager, DensityManager, MothClothShipRegistry, RodOfLevitationManager,
            YgannDiscoveries, YgannFragments, BodyUnitShipDeletes, EyeroscopeBlockEntity.Companion,
        )
    }

    /** Call one time from mod init: the VS2 event is global, not for one world. */
    fun init() {
        vsApi.beforeShipDeleteEvent.on { event, _ ->
            val server = ValkyrienSkiesMod.currentServer ?: return@on
            for (listener in listeners) notify(listener, server, event.ship)
        }
    }

    @Suppress("TooGenericExceptionCaught") // One listener's fault must not stop the others.
    private fun notify(listener: ShipDeleteListener, server: MinecraftServer, ship: ServerShip) {
        try {
            listener.onShipDeleted(server, ship)
        } catch (e: Exception) {
            LOG.error("{} failed to forget deleted ship {}", listener, ship.id, e)
        }
    }
}
