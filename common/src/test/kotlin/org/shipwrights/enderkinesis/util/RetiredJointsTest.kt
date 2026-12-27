package org.shipwrights.enderkinesis.util

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class RetiredJointsTest {

    @Test
    fun `a joint that VS no longer stores is done`() {
        assertEquals(RetireStep.DONE, retireStep(stored = false, liveIn = null, requestedIn = null))
        assertEquals(RetireStep.DONE, retireStep(stored = false, liveIn = "a", requestedIn = "a"))
    }

    @Test
    fun `a live joint gets one request`() {
        assertEquals(RetireStep.REQUEST, retireStep(stored = true, liveIn = "a", requestedIn = null))
        assertEquals(RetireStep.WAIT, retireStep(stored = true, liveIn = "a", requestedIn = "a"))
    }

    @Test
    fun `a request that a jump lost is made again where the joint comes back`() {
        assertEquals(RetireStep.WAIT, retireStep(stored = true, liveIn = null, requestedIn = "a"))
        assertEquals(RetireStep.REQUEST, retireStep(stored = true, liveIn = "b", requestedIn = null))
        assertEquals(RetireStep.REQUEST, retireStep(stored = true, liveIn = "b", requestedIn = "a"))
    }
}
