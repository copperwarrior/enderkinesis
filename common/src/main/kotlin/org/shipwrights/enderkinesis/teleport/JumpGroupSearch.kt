package org.shipwrights.enderkinesis.teleport

import it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue
import it.unimi.dsi.fastutil.longs.LongArrayList
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet

/** The bodies of one jump, and one root for each VS joint group in it. [roots] starts with the first root. */
class WidenedJumpGroup(val members: LongArray, val roots: LongArray)

/**
 * The bodies that jump with [start]: its [jointGroup], and transitively each joint group that a chain or vine of
 * [links] joins to a member, when the linked body [canJump]. Null when the group holds more than [cap] ships.
 * Bodies that are not ships ([isShip] false: chain links, concretions, vine nodes) jump too but do not count to the cap.
 */
@Suppress("LongParameterList") // Each lookup is a separate world query, injected so the search runs without a level.
fun widenJumpGroup(
    start: Long, cap: Int, jointGroup: (Long) -> LongArray, links: (Long) -> LongArray, canJump: (Long) -> Boolean,
    isShip: (Long) -> Boolean,
): WidenedJumpGroup? {
    require(cap > 0) { "jump group cap $cap" }
    val members = LongLinkedOpenHashSet()
    val roots = LongArrayList()
    val queue = LongArrayFIFOQueue()
    var ships = 0
    fun add(id: Long) {
        if (!members.add(id)) return
        queue.enqueue(id)
        if (isShip(id)) ships++
    }
    fun addGroup(root: Long): Boolean {
        roots.add(root)
        add(root)
        for (id in jointGroup(root)) add(id)
        return ships <= cap
    }
    if (!addGroup(start)) return null
    // Each member goes in the queue once, and VS holds a finite set of bodies, so the loop ends.
    while (!queue.isEmpty) {
        for (next in links(queue.dequeueLong())) {
            if (members.contains(next) || !canJump(next)) continue
            if (!addGroup(next)) return null
        }
    }
    return WidenedJumpGroup(members.toLongArray(), roots.toLongArray())
}
