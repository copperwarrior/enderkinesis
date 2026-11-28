package org.shipwrights.enderkinesis.entity

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class VoidDrakeDamageRuleTest {

    @Test
    fun `a player's hit counts, direct or by projectile`() {
        hurtsLikeDragon(fromPlayer = true, alwaysHurtsDragons = false, bypassesInvulnerability = false) shouldBe true
    }

    @Test
    fun `an explosion counts whoever caused it`() {
        hurtsLikeDragon(fromPlayer = false, alwaysHurtsDragons = true, bypassesInvulnerability = false) shouldBe true
    }

    @Test
    fun `the kill and void types count`() {
        hurtsLikeDragon(fromPlayer = false, alwaysHurtsDragons = false, bypassesInvulnerability = true) shouldBe true
    }

    @Test
    fun `mobs, fire, lava, falls, drowning, walls, cramming, freezing and magic from no player do not count`() {
        hurtsLikeDragon(fromPlayer = false, alwaysHurtsDragons = false, bypassesInvulnerability = false) shouldBe false
    }
}
