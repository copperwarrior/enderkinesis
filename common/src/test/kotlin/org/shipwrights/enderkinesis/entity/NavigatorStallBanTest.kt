package org.shipwrights.enderkinesis.entity

import net.minecraft.SharedConstants
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.server.Bootstrap
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.shipwrights.enderkinesis.entity.ConstriliarSurfaceNavigator.Node
import org.shipwrights.enderkinesis.entity.NavigatorTestWorld.Companion.CARRIER

/**
 * A walker inside a closed hull stalls at a door its body cannot pass (the planner's cells say it fits). Stalls must
 * close that door to later routes, and with no other door the search must find no way out.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class NavigatorStallBanTest {

    @BeforeAll
    fun bootstrap() {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
    }

    private val start = Node(BlockPos(0, 1, 0), Direction.DOWN)
    private val goal = Node(BlockPos(0, 1, -8), Direction.DOWN)

    /** A closed 7x4x7 room with a 1x2 door in the north wall and, when [southDoor], one in the south wall. */
    private fun hull(w: NavigatorTestWorld, southDoor: Boolean) {
        w.fill(-HALF, HALF, 1, HALF + 1, -HALF, HALF)
        w.clear(-HALF + 1, HALF - 1, 1, HALF, -HALF + 1, HALF - 1)
        w.clear(0, 0, 1, 2, NORTH_WALL, NORTH_WALL)
        if (southDoor) w.clear(0, 0, 1, 2, HALF, HALF)
    }

    /** Stalls the body [STALLS] times on each north-door node of each route, until a route keeps clear of that door. */
    private fun stallAtNorthDoor(world: NavigatorTestWorld, nav: ConstriliarSurfaceNavigator): List<Node> {
        var route = nav.planForTest(world.level, start, goal)
        assertTrue(route.any(::inNorthDoor)) { "the first route does not use the north door: ${fmt(route)}" }
        // The door has two cells: each round closes the ones the last route used.
        repeat(DOOR_CELLS + 1) {
            val squeeze = route.filter(::inNorthDoor)
            if (squeeze.isEmpty()) return route
            for (n in squeeze) repeat(STALLS) { nav.stallForTest(world.level, n) }
            route = nav.planForTest(world.level, start, goal)
        }
        return route
    }

    @Test
    fun stallsCloseTheSqueezeAndTheRouteTakesTheOtherDoor() {
        NavigatorTestWorld().use { world ->
            hull(world, southDoor = true)
            val nav = world.navigator(CARRIER)
            val route = stallAtNorthDoor(world, nav)
            assertTrue(nav.routeWhole && route.last().pos == goal.pos) { "no whole route after the stalls: ${fmt(route)}" }
            assertTrue(route.none(::inNorthDoor)) { "the route goes back into the stalled door: ${fmt(route)}" }
        }
    }

    @Test
    fun stallsAtTheOnlyDoorLeaveNoWayOut() {
        NavigatorTestWorld().use { world ->
            hull(world, southDoor = false)
            val nav = world.navigator(CARRIER)
            val route = stallAtNorthDoor(world, nav)
            assertFalse(nav.routeWhole) { "a whole route left the closed hull: ${fmt(route)}" }
            assertTrue(route.none(::inNorthDoor)) { "the route goes back into the stalled door: ${fmt(route)}" }
            assertTrue(nav.stallBlocks(-1L, 0, 1, NORTH_WALL) || nav.stallBlocks(-1L, 0, 2, NORTH_WALL)) {
                "the walls-in flood does not see the stalled door"
            }
        }
    }

    private fun inNorthDoor(n: Node) = n.pos.x == 0 && n.pos.z == NORTH_WALL && n.pos.y in 1..2

    private fun fmt(route: List<Node>) =
        route.joinToString(" ") { "${it.pos.x},${it.pos.y},${it.pos.z}/${it.face.name.lowercase()}" }

    private companion object {
        const val HALF = 4
        const val NORTH_WALL = -HALF
        const val DOOR_CELLS = 2
        const val STALLS = 2
    }
}
