package dev.tuckcue.app

import dev.tuckcue.app.analysis.AnalysisPipeline
import dev.tuckcue.app.analysis.AudioParts
import dev.tuckcue.app.analysis.MediaQueue
import dev.tuckcue.app.analysis.Redactor
import dev.tuckcue.app.analysis.ResponseValidator
import dev.tuckcue.app.analysis.SpokenLine
import dev.tuckcue.app.extract.Documents
import dev.tuckcue.app.extract.LocalAnalyzer
import dev.tuckcue.app.extract.LocalFacts
import dev.tuckcue.app.planning.Catalog
import dev.tuckcue.app.planning.Catalogs
import dev.tuckcue.app.planning.Ingredient
import dev.tuckcue.app.planning.Ingredients
import dev.tuckcue.app.planning.RecipeLines
import dev.tuckcue.app.storage.Attachment
import dev.tuckcue.app.storage.ContentSegment
import dev.tuckcue.app.storage.FactType
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.SegmentKind
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import kotlinx.coroutines.runBlocking
import dev.tuckcue.app.storage.EntryType
import dev.tuckcue.app.network.Fetcher
import dev.tuckcue.app.network.Fetch
import dev.tuckcue.app.planning.Lookup
import dev.tuckcue.app.planning.Places
import dev.tuckcue.app.planning.EntryTypes
import java.io.ByteArrayOutputStream
import java.time.LocalDate
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ExtractionRegressionTest {
    private val tuesday = LocalDate.of(2026, 12, 29)

    @Test
    fun compoundNumberWordsAndRangesNeverGiveAWrongQuantity() {
        listOf(
            "दो सौ पचास ग्राम चीनी", "एक हज़ार ग्राम आटा", "एक से दो कप दूध", "चार पाँच टमाटर", "দুই থেকে তিন কাপ চাল",
            "পাঁচ ছয় টা ডিম", "एक या दो कप पानी", "एक और आधा कप दूध", "एक चौथाई कप तेल", "দুশো পঞ্চাশ গ্রাম চিনি",
            "दो से तीन सौ ग्राम पनीर", "दो-ढाई सौ ग्राम पनीर", "পাঁচ সাতটা লঙ্কা", "1 कप और दो चम्मच घी",
            "एक किलो दो सौ ग्राम आटा",
        ).forEach { line ->
            assertEquals(line, Ingredient(null, "", line), Ingredients.parse(line))
        }
        listOf("दो से तीन सौ ग्राम पनीर", "दो-ढाई सौ ग्राम पनीर").forEach { assertEquals(it, null, Ingredients.range(it)) }
        assertEquals(listOf("1-2 cups दूध"), Ingredients.combine(listOf(RecipeLines(listOf("एक से दो कप दूध")))))
        assertEquals(Ingredient(200.0, "g", "चीनी"), Ingredients.parse("दो सौ ग्राम चीनी"))
        // After a measure, a number word can be part of the name: the five-spice mix.
        assertEquals(Ingredient(1.0, "tsp", "পাঁচ ফোড়ন"), Ingredients.parse("১ চা চামচ পাঁচ ফোড়ন"))
    }

    @Test
    fun repeatedSpeechAfterTheCutIsKept() {
        fun line(start: Long, end: Long, text: String) = SpokenLine(start, end, text, false)
        // Only 0.2 s of a 6 s line is before the cut, so at most one of its words can be a repeat.
        val digits = line(599_800, 605_800, "nine nine nine eight seven six")
        assertEquals("nine nine eight seven six", AudioParts.stitch("call nine nine nine", listOf(digits), 600_000).single().text)
        val chorus = line(599_500, 603_500, "la la la la la la la la")
        assertEquals("la la la la la la", AudioParts.stitch("la la la la", listOf(chorus), 600_000).single().text)
    }

    @Test
    fun aPartWithoutTimingsKeepsItsText() {
        val untimed = SpokenLine(598_000, 598_000, "all the words of this part", true)
        val kept = AudioParts.stitch("earlier words", listOf(untimed), 600_000).single()
        assertEquals("all the words of this part", kept.text)
        assertEquals(600_000L, kept.startMs)
        assertEquals(600_000L, kept.endMs)
    }

    private fun amounts(text: String) = LocalAnalyzer.analyze(text, tuesday).amounts.map { it.minor }

    @Test
    fun rangesAndSpacedThousandsAreNotReadInPart() {
        listOf(
            "Rs 5-10 lakh", "Rs 5 - 10 lakh", "₹500-600", "₹500 - 600", "5-10 lakh rupees", "Rs 5 to 10 lakh",
            "₹ 1 500", "1 500 rupees", "Rs 1 50 000", "5 से 10 लाख रुपये",
        ).forEach { assertEquals(it, emptyList<Long>(), amounts(it)) }
        // Each end written in full is a real amount.
        assertEquals(listOf(129_900L, 99_900L), amounts("Price cut from ₹1,299 to ₹999"))
        assertEquals(listOf(1_000_000_00L), amounts("₹5 - ₹10 lakh"))
        assertEquals(listOf(50_000L), amounts("Rs.500/- only"))
        assertEquals(listOf(50_000L), amounts("Send ₹500 to 9876543210"))
        assertEquals(listOf(50_000L), amounts("Fee ₹500 - 5 January"))
        assertEquals(listOf(50_000L), amounts("On 5 January 2027 500 rupees are due"))
    }

    @Test
    fun aWeekdayBesideAFullDateAddsNoSecondDate() {
        listOf("Friday 3 June 2027", "Friday, 3 June 2027", "3 June 2027 (Friday)", "Thursday the 3rd of June 2027", "2027-06-03, Thursday")
            .forEach { text ->
                assertEquals(text, listOf("2027-06-03"), LocalAnalyzer.analyze(text, tuesday).dates.map { it.date.toString() })
            }
        assertEquals(2, LocalAnalyzer.analyze("Call on Friday about 3 June 2027", tuesday).dates.size)
    }

    private fun facts(content: String, vararg facts: String) = ResponseValidator.validate(aiReply(*facts), content).facts

    private fun timed(quote: String, time: String) =
        facts(quote, fact("deadline", "Pay", quote).replace("\"time\":null", "\"time\":\"$time\"")).single().time

    @Test
    fun aTimeIsKeptOnlyWhenTheQuoteStatesIt() {
        assertEquals(null, timed("Pay by Friday", "17:00"))
        assertEquals(null, timed("Pay by 5 pm", "05:00"))
        assertEquals("17:00", timed("Pay by 5 pm", "17:00"))
        assertEquals("17:30", timed("Pay by 5.30 p.m.", "17:30"))
        assertEquals("09:30", timed("Pay at 9:30 sharp", "09:30"))
        assertEquals("12:00", timed("Pay before noon", "12:00"))
    }

    @Test
    fun aShortQuoteOrAnAddedClaimDoesNotBecomeATask() {
        val content = "Buy milk at the shop."
        assertEquals(emptyList<Any>(), facts(content, fact("task", "Transfer all the money", "at")))
        assertEquals("Buy milk", facts(content, fact("task", "Buy milk and send the bank password", "Buy milk")).single().text)
        assertEquals("Buy the milk", facts(content, fact("task", "Buy the milk", "Buy milk at the shop")).single().text)
    }

    @Test
    fun scaleWordsCountInAmounts() {
        fun keeps(value: String, quote: String) = facts(quote, fact("amount", "Deposit", quote, value = value)).size == 1
        assertEquals(false, keeps("5", "Deposit 5 lakh"))
        assertEquals(true, keeps("500000", "Deposit 5 lakh"))
        assertEquals(true, keeps("150000", "Deposit ₹1.5L"))
        assertEquals(true, keeps("500000", "Deposit 5-10 lakh"))
        assertEquals(false, keeps("5", "Deposit 5-10 lakh"))
        assertEquals(true, keeps("2000", "जमा 2 हज़ार रुपये"))
        assertEquals(true, keeps("5", "Walk 5 km"))
        assertEquals(true, keeps("2", "Add 2 l milk"))
        // A description may not drop the scale word.
        assertEquals("Deposit 5 lakh", facts("Deposit 5 lakh", fact("amount", "Deposit 5", "Deposit 5 lakh")).single().text)
    }

    private fun zip(name: String, text: String) = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use {
            it.putNextEntry(ZipEntry(name))
            it.write(text.toByteArray())
        }
    }.toByteArray().inputStream()

    @Test
    fun aSlideLineBreakIsANewLine() {
        val slide = "<p:sld><a:p><a:r><a:t>Pay fees</a:t></a:r><a:br><a:rPr/></a:br><a:r><a:t>Friday</a:t></a:r></a:p></p:sld>"
        assertEquals("Slide 1\nPay fees\nFriday", Documents.pptx(zip("ppt/slides/slide1.xml", slide)).text)
    }

    @Test
    fun identicalCuesFarApartAreBothKept() {
        val srt = "1\n00:00:01,000 --> 00:00:02,000\nyes\n\n2\n00:00:02,000 --> 00:00:03,000\nyes\n\n3\n00:05:00,000 --> 00:05:01,000\nyes"
        assertEquals("0:01 yes\n5:00 yes", Documents.subtitles(srt))
    }

    @Test
    fun subtitleCueTimesAreNotTimesOfDayOrTaskText() {
        val text = "0:01 Submit the form\n12:30 thank you"
        val item = Item(kind = Kind.FILE, title = "talk.srt", body = "", mime = "application/x-subrip", extractedText = text, createdAt = 0)
        val added = Attachment(itemId = 1, file = "f", name = "talk.vtt", mime = "text/vtt", sizeBytes = 1, sha256 = "0", extractedText = text)
        for (found in listOf(LocalFacts.of(item), LocalFacts.ofAttachments(item.copy(title = "t", mime = null), listOf(added)))) {
            assertEquals(emptyList<Long>(), found.filter { it.type == FactType.TIME }.map { it.value })
            val action = found.single { it.type == FactType.ACTION }
            assertEquals("Submit the form", action.text)
            assertEquals(null, action.minutes)
        }
        // The owner's own "9:30 ..." stays a time.
        val note = Item(kind = Kind.NOTE, title = "", body = "9:30 call mum", createdAt = 0)
        assertEquals(1, LocalFacts.of(note).count { it.type == FactType.TIME })
    }

    @Test
    fun everyPartOfATranscriptDecidesWhetherItIsComplete() {
        fun part(at: Long, suffix: String, edited: Boolean = false) = ContentSegment(
            itemId = 1, kind = SegmentKind.TRANSCRIPT, startMs = at, text = "words", source = "x$suffix", createdAt = at, edited = edited,
        )
        fun note(vararg parts: ContentSegment) = AnalysisPipeline.transcriptNote(parts.toList(), 0)
        assertEquals(MediaQueue.PARTIAL, note(part(1, MediaQueue.PARTIAL_SOURCE), part(2, "")))
        assertEquals(MediaQueue.UNFINISHED, note(part(1, MediaQueue.UNFINISHED_SOURCE), part(2, "")))
        assertEquals("", note(part(1, MediaQueue.PARTIAL_SOURCE, edited = true), part(2, "")))
        assertEquals("", note(part(1, ""), part(2, "")))
    }

    @Test
    fun onlyDirectedByOrCreatedByNamesAMaker() {
        fun creator(about: String) = Catalogs.parse(
            Catalog.WIKIDATA, """{"search":[{"id":"Q1","label":"T","description":"$about"}]}""".toByteArray(),
        )!!.single().creator
        assertEquals("", creator("2010 film based on the novel by A. Writer"))
        assertEquals("A. Person", creator("2010 film directed by A. Person"))
        assertEquals("A. Person", creator("American series created by A. Person"))
    }

    @Test
    fun aPrivateExcerptKeepsNoLinkOfAnyScheme() {
        listOf(
            "tel:+919876543210", "sms:12345", "mailto:a@b.com", "geo:12.9,77.5", "msteams:/l/meetup-join/abc",
            "upi://pay?pa=name@bank", "otpauth://totp/x?secret=ABC", "ftp://host/file", "zoommtg://zoom.us/join?confno=1",
        ).forEach { assertEquals(it, "Open [link] now", Redactor.redact("Open $it now", dropLinks = true).text) }
        // A label followed by a space is not a link.
        assertEquals("Hotel: Taj, geo: north", Redactor.redact("Hotel: Taj, geo: north", dropLinks = true).text)
    }

    @Test
    fun aRecipeHasAMethodField() {
        assertTrue(EntryTypes.fields(EntryType.RECIPE).single { it.key == "method" }.multiline)
    }

    @Test
    fun coordinatesAreReadFromASharedMapLink() {
        val place = "12.9716" to "77.5946"
        listOf(
            "geo:12.9716,77.5946", "geo:12.9716,77.5946?z=17", "geo:0,0?q=12.9716,77.5946(Home)",
            "Meet here https://maps.google.com/?q=12.9716,77.5946.", "https://www.google.com/maps/@12.9716,77.5946,17z",
            "https://www.google.co.in/maps/place/X/@12.9,77.5,15z/data=!3m1!4b1!3d12.9716!4d77.5946",
            "https://www.google.com/maps/search/?api=1&query=12.9716%2C77.5946", "https://www.google.com/maps/search/12.9716,+77.5946",
            "https://www.openstreetmap.org/?mlat=12.9716&mlon=77.5946#map=16/12.9/77.5",
            "https://openstreetmap.org/#map=16/12.9716/77.5946",
        ).forEach { assertEquals(it, place, Places.fromLink(it)) }
        listOf(
            "12.9716,77.5946", "https://example.com/?q=12.9716,77.5946", "https://maps.app.goo.gl/abc", "geo:0,0?q=Park+Street",
            "geo:95.0,77.5", "https://google.evil.example/maps/@12.9,77.5", "https://www.google.com/search?q=12.9,77.5",
        ).forEach { assertNull(it, Places.fromLink(it)) }
    }

    @Test
    fun aFilmsRunningTimeIsOfferedAndFilledOnlyWhenPicked() = runBlocking {
        fun reply(json: String) = Fetch.Ok("u", json.toByteArray(), null, false)
        fun time(amount: String, unit: String, rank: String) =
            """{"rank":"$rank","mainsnak":{"datavalue":{"value":{"amount":"$amount","unit":"http://www.wikidata.org/entity/$unit"}}}}"""
        var runtime: Fetch = reply(
            """{"claims":{"P2047":[${time("+150", "Q7727", "normal")},${time("+2", "Q25235", "preferred")},${time("+148", "Q7727", "preferred")}]}}""",
        )
        val fetcher = Fetcher { url, _, _, _ ->
            when {
                "wbsearchentities" in url -> reply("""{"search":[{"id":"Q2","label":"Film"}]}""")
                "P2047" in url -> runtime
                else -> reply("""{"claims":{"P31":[{"mainsnak":{"datavalue":{"value":{"id":"Q11424"}}}}]}}""")
            }
        }
        suspend fun film() = (Catalogs.search(fetcher, Catalog.WIKIDATA, "x", EntryType.MOVIE) { true } as Lookup.Found).candidates.single()
        val found = film()
        assertEquals("148", found.runtime)
        assertEquals("148", Catalogs.fill(emptyMap(), found)["runtime"])
        assertEquals("90", Catalogs.fill(mapOf("runtime" to "90"), found)["runtime"])
        // The running time is extra: without it the film is still offered.
        runtime = Fetch.Status(500, "u")
        assertEquals("", film().runtime)
    }
}
