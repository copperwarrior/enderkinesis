package org.shipwrights.enderkinesis.client

import dev.architectury.event.events.client.ClientPlayerEvent
import dev.architectury.networking.NetworkManager
import net.minecraft.client.Minecraft
import net.minecraft.core.BlockPos
import net.minecraft.network.chat.Component
import org.shipwrights.enderkinesis.blockentity.ClientDraftingTables
import org.shipwrights.enderkinesis.construction.DraftingTableNetwork
import org.shipwrights.enderkinesis.construction.PlanAnchor
import org.shipwrights.enderkinesis.construction.PlanKey
import org.shipwrights.enderkinesis.construction.PlanNetwork
import org.shipwrights.enderkinesis.construction.PlanRef
import org.shipwrights.enderkinesis.construction.TablePlacement
import org.shipwrights.enderkinesis.construction.TableView
import org.shipwrights.enderkinesis.construction.readPlanRef
import org.shipwrights.enderkinesis.construction.readTableView
import org.shipwrights.enderkinesis.construction.unclearPlanThought
import org.shipwrights.enderkinesis.construction.writePlanRef
import org.shipwrights.enderkinesis.construction.writeTablePlacement

/** Client side of the drafting table: the sketchbook, the table screen and its pending placement for the ghost. */
object DraftingTableClient {

    /** The plan and pending anchor the open table screen shows, in place of that table's own ghost. */
    class Preview(val table: BlockPos, val plan: PlanRef, val anchor: PlanAnchor)

    // Render and client thread only; the table screen sets it.
    var preview: Preview? = null
        private set

    /** The pick of an upload that lost blocks. The table screen that opens for it shows the thought. */
    private class UnclearPick(val table: BlockPos, val plan: PlanKey)

    // Client thread only.
    private var unclearPick: UnclearPick? = null

    /** Called when an upload that lost blocks is stored: an open plan screen hides the action bar, so it shows the thought itself. */
    fun showUnclearUpload() {
        val mc = Minecraft.getInstance()
        when (val screen = mc.screen) {
            is PlanChoiceScreen -> screen.showUnclearUpload()
            is DraftingTableScreen -> screen.think(unclearPlanThought())
            else -> mc.player?.displayClientMessage(unclearPlanThought(), true)
        }
    }

    private fun takeThought(view: TableView): Component? {
        val pick = unclearPick ?: return null
        if (pick.table != view.pos || pick.plan != view.plan?.key) return null
        unclearPick = null
        return unclearPlanThought()
    }

    internal fun showPreview(next: Preview?) {
        preview = next
    }

    fun init() {
        ClientPlayerEvent.CLIENT_PLAYER_QUIT.register {
            preview = null
            unclearPick = null
            ClientDraftingTables.loaded.clear()
        }
        NetworkManager.registerReceiver(NetworkManager.Side.S2C, DraftingTableNetwork.OPEN_SKETCHBOOK) { buf, ctx ->
            val view = buf.readTableView()
            val count = buf.readVarInt().coerceIn(0, PlanNetwork.MAX_LISTED_PLANS)
            val plans = ArrayList<PlanRef>(count)
            repeat(count) { buf.readPlanRef()?.let(plans::add) }
            ctx.queue {
                Minecraft.getInstance().setScreen(
                    PlanChoiceScreen(
                        plans,
                        onPick = { ref, missingBlocks -> choose(view.pos, ref, missingBlocks) },
                        // A table with a plan goes on to its screen, so Build is one click away.
                        onCancel = { if (view.plan != null) Minecraft.getInstance().setScreen(DraftingTableScreen(view)) },
                        shipSize = view.shipSize,
                        onCapture = { captureShip(view.pos, it) },
                    ),
                )
            }
        }
        NetworkManager.registerReceiver(NetworkManager.Side.S2C, DraftingTableNetwork.STATE) { buf, ctx ->
            val view = buf.readTableView()
            val open = buf.readBoolean()
            ctx.queue {
                val mc = Minecraft.getInstance()
                val screen = mc.screen
                if (screen is DraftingTableScreen && screen.table == view.pos) {
                    screen.update(view)
                } else if (open) {
                    mc.setScreen(DraftingTableScreen(view, takeThought(view)))
                }
            }
        }
    }

    private fun choose(table: BlockPos, ref: PlanRef, missingBlocks: Boolean) {
        unclearPick = if (missingBlocks) UnclearPick(table, ref.key) else null
        DraftingTableNetwork.send(DraftingTableNetwork.CHOOSE, table) { it.writePlanRef(ref) }
    }

    fun place(table: BlockPos, placement: TablePlacement) =
        DraftingTableNetwork.send(DraftingTableNetwork.PLACE, table) { it.writeTablePlacement(placement) }

    fun build(table: BlockPos) = DraftingTableNetwork.send(DraftingTableNetwork.BUILD, table)

    fun recruit(table: BlockPos) = DraftingTableNetwork.send(DraftingTableNetwork.RECRUIT, table)

    fun toggleBuildable(table: BlockPos) = DraftingTableNetwork.send(DraftingTableNetwork.TOGGLE_BUILDABLE, table)

    fun stop(table: BlockPos) = DraftingTableNetwork.send(DraftingTableNetwork.STOP, table)

    fun askSketchbook(table: BlockPos) = DraftingTableNetwork.send(DraftingTableNetwork.ASK_SKETCHBOOK, table)

    fun captureShip(table: BlockPos, name: String) =
        DraftingTableNetwork.send(DraftingTableNetwork.CAPTURE_SHIP, table) { it.writeUtf(name, PlanRef.MAX_NAME) }
}
