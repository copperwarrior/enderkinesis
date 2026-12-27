package org.shipwrights.enderkinesis.spell

import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.shipwrights.enderkinesis.spell.Element.CHAOS
import org.shipwrights.enderkinesis.spell.Element.WINTER
import org.shipwrights.enderkinesis.spell.Element.PYRE
import org.shipwrights.enderkinesis.spell.Element.QUINTESSENCE
import org.shipwrights.enderkinesis.spell.Element.SUNFIRE

class InscriptionTest {

    @Test
    fun `a full scroll takes no new glyph but still resolves`() {
        val full = List(Inscription.MAX_GLYPHS) { PYRE }
        Inscription.inscribe(full, CHAOS).shouldBeNull()
        Inscription.inscribe(full, WINTER).shouldNotBeNull().glyphs.size shouldBe 6
        Inscription.inscribe(full, QUINTESSENCE).shouldNotBeNull().glyphs.last() shouldBe SUNFIRE
    }
}
