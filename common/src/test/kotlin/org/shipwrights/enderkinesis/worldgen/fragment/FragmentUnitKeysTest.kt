package org.shipwrights.enderkinesis.worldgen.fragment

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class FragmentUnitKeysTest {

    private fun site(x: Int, z: Int, seed: Long) = FragmentSite(x, 100, z, 4, seed)

    @Test
    fun `sites that pairs join share the key of the lowest seed`() {
        val sites = listOf(site(0, 0, 30L), site(10, 0, 10L), site(20, 0, 20L))
        val pairs = listOf(FragmentPair(FragmentEnd(sites[0]), FragmentEnd(sites[1])), FragmentPair(FragmentEnd(sites[1]), FragmentEnd(sites[2])))
        val keys = fragmentUnitKeys(sites, pairs)
        for (s in sites) assertEquals(fragmentUnitKey(10L), keys[s.seed])
    }

    @Test
    fun `the key does not depend on site order and a lone site keys itself`() {
        val sites = listOf(site(0, 0, 7L), site(8, 0, 5L), site(16, 0, 9L))
        val pairs = clusterPairs(sites)
        assertEquals(fragmentUnitKeys(sites, pairs), fragmentUnitKeys(sites.reversed(), pairs))
        assertEquals(mapOf(42L to fragmentUnitKey(42L)), fragmentUnitKeys(listOf(site(0, 0, 42L)), emptyList()))
    }
}
