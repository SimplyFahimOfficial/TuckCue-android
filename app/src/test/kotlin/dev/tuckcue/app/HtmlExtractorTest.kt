package dev.tuckcue.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HtmlExtractorTest {
    @Test
    fun readsOpenGraphJsonLdAndArticleText() {
        val page = HtmlExtractor.extract(
            """
            <html><head><title>Fallback</title>
            <meta property="og:title" content="Aloo curry">
            <meta name="description" content="A synthetic recipe">
            <script type="application/ld+json">{"@graph":[{"@type":"Recipe","recipeIngredient":["500 g potato","salt"]}]}</script>
            </head><body><nav><p>Menu</p></nav>
            <article><h1>Aloo curry</h1><p>Boil the potatoes.</p><ul><li>Serve hot.</li></ul></article>
            <script>document.write("ignored")</script></body></html>
            """,
            "https://example.org/",
        )
        assertEquals("Aloo curry", page.title)
        assertEquals("A synthetic recipe", page.description)
        assertEquals(listOf("Recipe"), page.types)
        assertEquals(listOf("500 g potato", "salt"), page.ingredients)
        assertTrue("Boil the potatoes." in page.text && "Serve hot." in page.text)
        assertFalse("Menu" in page.text || "ignored" in page.text)
    }

    @Test
    fun survivesBrokenMarkupAndJson() {
        val page = HtmlExtractor.extract("<div><p>Only text<script type='application/ld+json'>{oops", "https://example.org/")
        assertTrue(page.types.isEmpty())
        assertTrue("Only text" in page.text)
    }
}
