package dev.tuckcue.app

import dev.tuckcue.app.capture.SharedText
import org.junit.Assert.assertEquals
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
            SharedText.comparisonUrl("https://youtu.be/x/?utm_source=a&si=2"),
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
}
