package org.shipwrights.enderkinesis.sselith

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test

class SselithTest {

    @Test
    fun `sketch tags pass through untranslated`() {
        val tag = "[sketch=minecraft:oak_stairs[facing=north] size=60 seed=3]"
        val entity = "[sketch:entity=minecraft:sheep{CustomName:'\"%s book\"'}]"
        val out = Sselith.translate("The book shows $tag\n$entity here.")
        out shouldContain tag
        out shouldContain entity
    }

    @Test
    fun `scroll does not unravel the holy phrase after the paginator splits it`() {
        val phrase = "vraestmorocht-schest-kelkargh-skarn-moroch"
        val page = BookPaginator.paginate("Zhol $phrase, zhol.").joinToString("\n")
        val out = Sselith.translateToEnglish(page, 1.0, java.util.Random(0))
        out.replace("\n", "") shouldContain phrase
        out.count { it == '\n' } shouldBe page.count { it == '\n' }
    }

    @Test
    fun `format placeholders are preserved in order`() {
        val out = Sselith.translate("Gave %1\$s × %2\$d to %3\$s")
        out shouldContain "%1\$s"
        out shouldContain "%2\$d"
        out shouldContain "%3\$s"
        check(out.indexOf("%1\$s") < out.indexOf("%2\$d") && out.indexOf("%2\$d") < out.indexOf("%3\$s")) {
            "Placeholder order must be preserved: $out"
        }
    }

    @Test
    fun `escaped percent and simple placeholders survive`() {
        // A leading placeholder must not be corrupted by sentence-casing ('%s' must stay '%s').
        val out = Sselith.translate("%s is %d%% complete")
        out shouldContain "%s"
        out shouldContain "%d"
        out shouldContain "%%"
    }

    @Test
    fun `line breaks are preserved`() {
        val out = Sselith.translate("Hello.\nWorld.")
        out.lines().size shouldBe 2
    }
}
