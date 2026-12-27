package org.shipwrights.enderkinesis.vine

import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import org.junit.jupiter.api.Test
import org.valkyrienskies.core.api.chains.ChainId

class LightVineTest {
    private fun vine(spacing: Double) = WoggakVine(1L, ChainId(1L), WoggakVineAnchor(null), WoggakVineAnchor(null), spacing = spacing)

    @Test
    fun `a cut takes as much rope and pays as many items as on a normal vine`() {
        val length = 24.0
        fun cut(spacing: Double, at: Double): List<Double> {
            val parts = fineParts(spacing)
            val links = strikeLinks(length, spacing) * parts
            val along = at / length * links / parts
            val link = fineLinkAt(floor(along).toInt(), along - floor(along), parts)
            return unbrokenRuns(links + 1, setOf(link)).map { (it.last - it.first) * length / links }
        }
        for (at in listOf(3.1, 7.7, 12.0, 20.4)) {
            val light = cut(lightVineSpacing(VINE_WIDTH), at)
            val normal = cut(VINE_TARGET_SPACING, at)
            light.size shouldBe normal.size
            length - light.sum() shouldBe (length - normal.sum() plusOrMinus 0.05)
            for (i in light.indices) {
                light[i] shouldBe (normal[i] plusOrMinus 0.45)
                (abs(woggakVineRefund(light[i]) - woggakVineRefund(normal[i])) <= 1) shouldBe true
            }
        }
    }

    @Test
    fun `a joint and a fire front keep their place on a piece that VS lays out again`() {
        val spacing = lightVineSpacing(VINE_WIDTH)
        val fineLength = 1.05 / 3
        val run = 13..60
        val piece = splitPiece(run, vine(spacing), fineLength * (run.last - run.first))
        piece.links shouldBe ceil(fineLength * 47 / spacing).toInt()
        piece.holds(4) shouldBe false
        piece.holds(5) shouldBe true
        piece.holds(20) shouldBe true
        piece.holds(21) shouldBe false
        val step = fineLength * 47 / piece.links
        for (node in 5..20) {
            (piece.nodeOf(node) in 0..piece.links) shouldBe true
            piece.nodeOf(node) * step shouldBe ((node * 3 - 13) * fineLength plusOrMinus step * 0.5 + 1e-9)
        }
        piece.linkOf(13) shouldBe 0
        piece.linkOf(59) shouldBe piece.links * 3 - 1
    }

    @Test
    fun `an extension gives the paid blocks and no link gets over the spacing`() {
        val spacing = lightVineSpacing(VINE_WIDTH)
        var rest = 5.0
        var links = respacedLinks(rest, spacing)
        repeat(30) {
            rest += BLOCKS_PER_ITEM
            val grown = lengthenedLinks(links, rest, spacing)
            (grown >= links) shouldBe true
            rest / grown shouldBeLessThan spacing + 1e-6
            links = grown
        }
        links shouldBe respacedLinks(rest, spacing)
    }
}
