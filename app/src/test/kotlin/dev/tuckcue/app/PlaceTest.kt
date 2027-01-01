package dev.tuckcue.app

import dev.tuckcue.app.search.Snippet
import dev.tuckcue.app.storage.ContentSegment
import dev.tuckcue.app.storage.SegmentKind
import dev.tuckcue.app.ui.Place
import dev.tuckcue.app.ui.Route
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaceTest {
    private fun segment(kind: SegmentKind, text: String, page: Int? = null, ms: Long? = null, region: String? = null) =
        ContentSegment(itemId = 1, attachmentId = 7, kind = kind, page = page, startMs = ms, region = region, text = text,
            source = "synthetic", createdAt = 0)

    @Test
    fun aMatchLeadsToItsPageMomentOrArea() {
        val segments = listOf(
            segment(SegmentKind.PAGE, "the wombat chapter begins", page = 2),
            segment(SegmentKind.PAGE, "the wombat\nappendix", page = 3),
            segment(SegmentKind.TRANSCRIPT, "the wombat speaks", ms = 3_725_000),
            segment(SegmentKind.REGION, "Library timetable", region = "0.0,0.5,1.0,0.6"),
            segment(SegmentKind.VISION, "Possible film: Wombat", region = null, ms = 5_000),
        )
        assertEquals(Place(7, page = 3), Place.of(segments, "Page 3 · …wombat appendix"))
        assertEquals(Place(7, ms = 3_725_000), Place.of(segments, "62:05 · the wombat speaks"))
        assertEquals(Place(7, region = "0.0,0.5,1.0,0.6"), Place.of(segments, "Library timetable"))
        // A snippet running across paragraphs is found by the word it highlighted.
        assertEquals(
            Place(7, region = "0.0,0.5,1.0,0.6"),
            Place.of(segments, Snippet("…heading Library timetable footer…", listOf(17..25))),
        )
        assertNull(Place.of(segments, "not in any file"))
        assertNull(Place.of(segments, "Possible film: Wombat"))
    }

    @Test
    fun aPlaceTravelsInTheRoute() {
        for (place in listOf(Place(0, page = 4), Place(2, ms = 90_000), Place(0, region = "0.1,0.2,0.3,0.4"))) {
            val route = Route.at(12, place)
            assertEquals(place, Route.place(route))
            assertEquals(12L, Route.id(route, if (place.page != null) Route.PDF else Route.MEDIA))
        }
        assertNull(Route.place(Route.pdf(12)))
    }
}
