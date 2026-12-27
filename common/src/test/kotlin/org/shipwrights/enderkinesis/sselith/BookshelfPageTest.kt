package org.shipwrights.enderkinesis.sselith

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import java.math.BigInteger
import java.util.Random
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.shipwrights.enderkinesis.sselith.BookshelfPage.Address
import org.shipwrights.enderkinesis.sselith.BookshelfPage.Language

class BookshelfPageTest {

    companion object {
        @JvmStatic
        @BeforeAll
        fun holdTables() = BookshelfPage.acquire()

        @JvmStatic
        @AfterAll
        fun releaseTables() = BookshelfPage.release()
    }

    @Test
    fun `locate inverts pageAt in both libraries`() {
        for (language in Language.entries) {
            val total = BookshelfPage.total(language)
            val indices = listOf(BigInteger.ZERO, BigInteger.ONE, total / BigInteger.TWO, total - BigInteger.ONE)
            for (index in indices) {
                BookshelfPage.locate(BookshelfPage.pageAt(language, index)) shouldContain Address(language, index)
            }
        }
    }

    @Test
    fun `every library page has exactly one placeable location, which shows it`() {
        val rng = Random(5)
        for (language in Language.entries) {
            val total = BookshelfPage.total(language)
            repeat(50) {
                val index = BigInteger(total.bitLength(), rng).mod(total)
                val page = BookshelfPage.pageAt(language, index)
                val found = BookshelfPage.locations(page)
                found.size shouldBe 1
                val (x, y, z, parallel) = found[0]
                BookshelfPage.isPlaceable(x, y, z) shouldBe true
                BookshelfPage.text(x, y, z, parallel) shouldBe page
            }
        }
    }

    @Test
    fun `text outside the library is rejected`() {
        BookshelfPage.locate("").shouldBeEmpty()
        BookshelfPage.locate("hello-world").shouldBeEmpty()
        val page = BookshelfPage.text(7, 0, 7, BigInteger.ZERO)
        BookshelfPage.locate(page.replace('\n', ' ')).shouldBeEmpty()
    }
}
