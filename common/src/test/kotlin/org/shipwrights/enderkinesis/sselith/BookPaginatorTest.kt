package org.shipwrights.enderkinesis.sselith

import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class BookPaginatorTest {

    /** The core invariant: no produced line overflows the page width and
     *  no page exceeds the line cap. */
    private fun assertWellFormed(pages: List<String>) {
        for (page in pages) {
            val lines = page.split('\n')
            lines.size shouldBeLessThanOrEqual BookPaginator.LINES_PER_PAGE
            for (line in lines) {
                BookPaginator.stringWidth(line) shouldBeLessThanOrEqual BookPaginator.PAGE_WIDTH
            }
        }
    }

    @Test
    fun `a long paragraph wraps and stays within page bounds`() {
        val text = ("zhaelk regarnkh leamorgh serkhegh maerkharn ".repeat(60)).trim()
        val pages = BookPaginator.paginate(text)
        pages.size shouldBeGreaterThan 1
        assertWellFormed(pages)
    }

    @Test
    fun `a single over-long token is hard-split to fit`() {
        val giant = "z".repeat(200)
        val pages = BookPaginator.paginate(giant)
        assertWellFormed(pages)
    }

    @Test
    fun `unwrap gives back the text of each section`() {
        val first = "Zhaelk Tesk\n\n" + "za vraestmorocht-schest-kelkargh-skarn-moroch, okht zhol velkt ".repeat(12).trim()
        val second = "Regarnkh\n\n" + "zhaelk regarnkh leamorgh ".repeat(40).trim()
        val pages = BookPaginator.paginate(first) + BookPaginator.paginate(second)
        BookPaginator.unwrap(pages) shouldBe listOf(first, second)
    }
}
