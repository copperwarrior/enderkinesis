package org.shipwrights.enderkinesis.entity

/** A leg that stands on nothing, in the support ids that [footDeck] reads. */
internal const val NO_FOOT = -2L
private const val WORLD = -1L
private const val FEET_TO_BOARD = 2

/**
 * The ship that carries the body, or -1 for the world. [below] is the ship that the probe under the body found (it
 * misses a wall or a ceiling), [last] the result of the tick before, and [feet] what each leg stands on: a ship id, -1
 * for the world, or [NO_FOOT].
 *
 * Two feet board a ship and one holds it, so a trot does not drop the deck at each step. More feet on another support
 * end it at once. Feet on another ship also win over [below], which can still see the hull that the walker left.
 */
internal fun footDeck(below: Long, last: Long, feet: LongArray): Long {
    if (below != WORLD && feet.any { it == below }) return below
    var best = WORLD
    var bestCount = 0
    for (id in feet) {
        if (id == NO_FOOT || id == WORLD) continue
        val count = feet.count { it == id }
        if (count > bestCount || (count == bestCount && id == last)) {
            best = id
            bestCount = count
        }
    }
    val boards = bestCount >= FEET_TO_BOARD || (below == WORLD && bestCount > 0 && best == last)
    return if (boards && bestCount >= feet.count { it == WORLD }) best else below
}

/** The ship whose grid a route uses, or -1 for the world: the start and the goal must be on the same ship. [startDeck] is
 *  the walker's footing and [goalDeck] the ship that holds the order; where one is -1, [probe] looks under the start
 *  (false) or the goal (true). */
internal fun routeFrame(startDeck: Long, goalDeck: Long, probe: (Boolean) -> Long): Long {
    val start = if (startDeck != WORLD) startDeck else probe(false)
    if (start == WORLD) return WORLD
    val goal = if (goalDeck != WORLD) goalDeck else probe(true)
    return if (start == goal) start else WORLD
}

/** True when the feet, not the floor that the hover rays met, must hold a body that goes round an edge: the floor is
 *  [groundDrop] under the plate, out of [reach], and the feet are [feetDrop] under it, in reach. The hover pulls through
 *  the feet, so a target on that far floor drives the body down faster than a fall. */
internal fun feetHoldOverEdge(groundDrop: Double, feetDrop: Double, reach: Double, margin: Double): Boolean =
    groundDrop > reach && feetDrop >= -margin && feetDrop <= reach

/** True when nothing holds the body and it has dropped [longFall]: a jump, a small drop or one standing foot is no fall.
 *  [topY] is where the fall began, NaN for none. */
@Suppress("LongParameterList") // Plain numbers keep the rule testable without a walker.
internal fun fallsFree(flailing: Boolean, jumping: Boolean, standingFeet: Int, topY: Double, y: Double, longFall: Double): Boolean =
    flailing && !jumping && standingFeet == 0 && topY - y >= longFall
