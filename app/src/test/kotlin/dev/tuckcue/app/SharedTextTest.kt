package dev.tuckcue.app

import dev.tuckcue.app.capture.SharedText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** Synthetic payloads shaped like common share text. Not captured from real apps. */
class SharedTextTest {
    private val payloads = mapOf(
        "Instagram" to "https://www.instagram.com/reel/SYNTHETIC1/?igsh=abc123",
        "YouTube" to "https://youtu.be/SYNTHETIC1?si=abc123",
        "YouTube Shorts" to "https://youtube.com/shorts/SYNTHETIC1?si=abc123",
        "Pinterest" to "https://pin.it/SYNTHETIC1",
        "Reddit" to "A potato recipe\nhttps://www.reddit.com/r/synthetic/comments/abc/potato/",
        "Facebook" to "https://www.facebook.com/share/p/SYNTHETIC1/",
        "X" to "Read this https://x.com/synthetic/status/1?s=46",
        "Threads" to "https://www.threads.net/@synthetic/post/SYNTHETIC1",
        "Google Maps" to "Synthetic Cafe\n12 Example Road\nhttps://maps.app.goo.gl/SYNTHETIC1",
        "Spotify" to "https://open.spotify.com/track/SYNTHETIC1?si=abc123",
        "Browser" to "https://example.org/articles/search?q=a+b#part-2",
    )

    @Test
    fun everyPayloadShapeYieldsExactlyItsUrlUnchanged() {
        payloads.forEach { (app, text) ->
            val expected = text.substring(text.indexOf("https://"))
            assertEquals(app, listOf(expected), SharedText.urls(text))
        }
    }

    @Test
    fun punctuationAndBracketsBelongToTheSentence() {
        assertEquals(listOf("https://example.org/a"), SharedText.urls("See (https://example.org/a)."))
        assertEquals(
            listOf("https://en.wikipedia.org/wiki/A_(b)"),
            SharedText.urls("https://en.wikipedia.org/wiki/A_(b)"),
        )
    }

    @Test
    fun malformedAndUnsupportedSchemesAreNotUrls() {
        listOf("", "http://", "https:// space", "file:///data/x", "javascript:alert(1)", "content://x/y").forEach {
            assertEquals(it, emptyList<String>(), SharedText.urls(it))
        }
    }

    @Test
    fun comparisonDropsTrackingButKeepsMeaningfulParameters() {
        assertEquals(
            SharedText.comparisonUrl("https://YouTu.be/x?si=1"),
            SharedText.comparisonUrl("HTTPS://youtu.be/x?utm_source=a&si=2"),
        )
        assertEquals("https://example.org/w?v=1#t", SharedText.comparisonUrl("https://example.org/w?v=1&fbclid=z#t"))
        assertEquals("not a url", SharedText.comparisonUrl("not a url"))
        assertEquals("https://example.org/v?si=2", SharedText.comparisonUrl("https://example.org/v?si=2"))
    }

    @Test
    fun titlePrefersSubjectThenFirstLineThenHost() {
        assertEquals("Page title", SharedText.title("https://example.org", "Page title"))
        assertEquals("Synthetic Cafe", SharedText.title(payloads.getValue("Google Maps"), null))
        assertEquals("pin.it", SharedText.title(payloads.getValue("Pinterest"), "  "))
    }

    @Test
    fun comparisonKeepsApartLinksThatMayNameDifferentPages() {
        fun same(a: String, b: String) = assertEquals(SharedText.comparisonUrl(a), SharedText.comparisonUrl(b))
        fun apart(a: String, b: String) = assertNotEquals(SharedText.comparisonUrl(a), SharedText.comparisonUrl(b))
        // A server may serve /report and /report/ differently.
        apart("https://example.org/report", "https://example.org/report/")
        apart("https://youtu.be/x", "https://youtu.be/x/")
        // An empty path and "/" are the same request.
        same("https://example.org", "https://example.org/")
        same("https://Example.ORG/a", "https://example.org/a")
        apart("https://example.org/A", "https://example.org/a")
        apart("https://example.org/a%2Fb", "https://example.org/a/b")
        apart("https://example.org/?a=1&b=2", "https://example.org/?b=2&a=1")
        apart("https://example.org/?a=1", "https://example.org/?a=1&a=1")
        apart("https://example.org/a#one", "https://example.org/a#two")
        apart("https://example.org/a?", "https://example.org/a")
        same("https://example.org/a?utm_source=x", "https://example.org/a")
        same("https://example.org:8080/a", "https://EXAMPLE.org:8080/a")
        apart("https://example.org:8080/a", "https://example.org/a")
        apart("https://User@example.org/a", "https://user@example.org/a")
        // java.net.URI gives no host for "_" names; the authority is still compared and cleaned.
        assertEquals("https://my_site.example.org/a", SharedText.comparisonUrl("https://My_Site.example.org/a?utm_source=x"))
        apart("https://User@my_site.example.org/a", "https://user@my_site.example.org/a")
        same("https://User@My_Site.example.org:8080/a", "https://User@my_site.EXAMPLE.org:8080/a")
        same("https://my_site.youtube.com/v?si=1", "https://my_site.youtube.com/v")
        assertEquals("https://example.org/a?b=2&a=1", SharedText.comparisonUrl("https://example.org/a?utm_medium=m&b=2&gclid=g&a=1"))
    }
}
