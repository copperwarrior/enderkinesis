package org.shipwrights.enderkinesis.broomstick

import net.minecraft.core.registries.Registries
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.packs.resources.ResourceManager
import net.minecraft.tags.TagKey
import org.shipwrights.enderkinesis.util.modelY
import org.shipwrights.enderkinesis.util.shipyardShiftSince
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.ships.LoadedServerShip
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.assembly.ShipModelOffset

/**
 * Marks a ship as a broomstick. Saved with the ship. The box holds all its blocks in the shipyard; it can be too big
 * after a block goes, and [BroomstickGuard] makes it tight again. Read the mark only through [broomstickMark].
 */
class BroomstickShip {
    var alongX: Boolean = true
    var lampAtMin: Boolean = true
    /** Length of the build at scale 1, in blocks. */
    var length: Double = 1.0
    /** The scale at the end of the shrink. */
    var scale: Double = 1.0
    /** Enchantment levels of the stack that last put the ship down. */
    var goodspeed: Int = 0
    var agility: Int = 0
    var sidecar: Int = 0
    /** Love of the Mother: the broomstick and its riders reflect projectiles. */
    var love: Int = 0
    /** The end layers of the build, in shipyard blocks along the broomstick. */
    var first: Int = 0
    var last: Int = 0
    /** The most cells across and high, from the ritual. */
    var maxWidth: Int = 1
    var minX: Int = 0
    var minY: Int = 0
    var minZ: Int = 0
    var maxX: Int = 0
    var maxY: Int = 0
    var maxZ: Int = 0
    /** The y of the ship's [ShipModelOffset] that [minY] and [maxY] agree with. */
    var modelY: Int = 0
    /** The block tags of the ritual that made it, so the broomstick does not need the ritual data later. */
    var lampTag: String? = null
    var tailTag: String? = null
    /** False while the lamp end has no lamp or the tail end has no tail: the broomstick then falls as a plain ship. */
    var flies: Boolean = true

    // The data pack resources of the last check of the ends, or null when a check is due. Not saved, so a load checks.
    // Private: the serializer would save a property with a getter.
    @Transient private var checkedWith: ResourceManager? = null

    /** A block changed, or the ship came back from its item. */
    fun checkEndsAgain() {
        checkedWith = null
    }

    /** Works out [flies] when a check is due. While a chunk of the ends is not loaded, [flies] stays and the check waits. */
    fun updateFlies(level: ServerLevel) {
        // A reload makes new resources in the same step in which it changes the block tags.
        val resources = level.server.resourceManager
        if (checkedWith === resources) return
        val lamp = lampTag?.let(ResourceLocation::tryParse) ?: return
        val tail = tailTag?.let(ResourceLocation::tryParse) ?: return
        val ends = level.endsOf(this, TagKey.create(Registries.BLOCK, lamp), TagKey.create(Registries.BLOCK, tail)) ?: return
        checkedWith = resources
        flies = ends.fly(lampAtMin)
    }
}

// Functions, not properties: the serializer would save a property.
internal fun BroomstickShip.box() = BroomstickBox(minX, minY, minZ, maxX, maxY, maxZ)

internal fun BroomstickShip.setBox(box: BroomstickBox) {
    minX = box.minX
    minY = box.minY
    minZ = box.minZ
    maxX = box.maxX
    maxY = box.maxY
    maxZ = box.maxZ
}

internal fun BroomstickShip.limits() = BroomstickLimits(alongX, first, last, maxWidth)

@OptIn(GameTickOnly::class, VsBeta::class) // Called on the server thread.
internal fun LoadedServerShip.isBroomstick(): Boolean = getAttachment(BroomstickShip::class.java) != null

/**
 * The broomstick mark of this ship, or null. VS2 can shift the shipyard blocks in y when a ship changes dimension. It
 * lowers [ShipModelOffset] by the same shift before it copies the blocks, so the box follows here at each read.
 */
@OptIn(GameTickOnly::class, VsBeta::class) // Called on the server thread.
internal fun LoadedServerShip.broomstickMark(): BroomstickShip? {
    val mark = getAttachment(BroomstickShip::class.java) ?: return null
    val shift = shipyardShiftSince(mark.modelY)
    if (shift != 0) {
        mark.minY += shift
        mark.maxY += shift
        mark.modelY = modelY
    }
    return mark
}
