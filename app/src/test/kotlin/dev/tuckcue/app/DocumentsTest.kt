package dev.tuckcue.app

import dev.tuckcue.app.extract.ContentExtractor
import dev.tuckcue.app.extract.Documents
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class DocumentsTest {
    private fun zip(vararg parts: Pair<String, String>) = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { zip ->
            parts.forEach { (name, text) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
        }
    }.toByteArray().inputStream()

    @Test
    fun epubChaptersFollowTheSpine() {
        val opf = """<package><manifest><item id="a" href="text/first%20one.xhtml"/><item id="b" href="text/second.xhtml"/></manifest>
            <spine><itemref idref="a"/><itemref idref="b"/></spine></package>"""
        val read = Documents.epub(
            zip(
                "mimetype" to "application/epub+zip",
                "book/text/second.xhtml" to "<html><body><h1>Two</h1><p>Second &amp; last.</p></body></html>",
                "book/content.opf" to opf,
                "book/text/first one.xhtml" to
                    "<html><head><title>x</title><style>p{}</style></head><body><p>One.</p><script>alert(1)</script></body></html>",
            ),
        )
        assertEquals("One.\n\nTwo\nSecond & last.", read.text)
        assertFalse(read.cut)
    }

    @Test
    fun xlsxCellsComeOutRowByRow() {
        val read = Documents.xlsx(
            zip(
                "xl/worksheets/sheet1.xml" to """<worksheet><sheetData>
                    <row><c t="s"><v>0</v></c><c t="s"><v>1</v></c></row>
                    <row><c t="inlineStr"><is><t>Rent</t></is></c><c><v>1200</v></c></row>
                    <row><c t="s"><v>99</v></c></row></sheetData></worksheet>""",
                "xl/sharedStrings.xml" to "<sst><si><t>Item</t></si><si><r><t>Amo</t></r><r><t>unt</t></r></si></sst>",
            ),
        )
        assertEquals("Item\tAmount\nRent\t1200", read.text)
        assertFalse(read.cut)
    }

    @Test
    fun anExpandingArchiveIsCutRatherThanRead() {
        val huge = "<p>" + "word ".repeat(1_000_000) + "</p>"
        val read = Documents.epub(zip("a.xhtml" to huge, "b.xhtml" to huge, "c.xhtml" to huge))
        assertTrue(read.cut)
        assertTrue(read.text.length <= ContentExtractor.MAX_TEXT)
        // A large part that is only skipped counts too.
        val skipped = Documents.xlsx(
            zip("padding.bin" to "0".repeat(70 shl 20), "xl/worksheets/sheet1.xml" to "<row><c><v>1</v></c></row>"),
        )
        assertEquals("", skipped.text)
        assertTrue(skipped.cut)
    }

    @Test
    fun xlsxDateCellsComeOutAsDates() {
        fun read(workbook: String = "<workbook/>") = Documents.xlsx(
            zip(
                "xl/workbook.xml" to workbook,
                "xl/worksheets/sheet1.xml" to """<worksheet><row><c s="1"><v>46027</v></c><c s="2"><v>46027.5</v></c>
                    <c s="3"><v>0.25</v></c><c s="4"><v>46027</v></c><c s="0"><v>46027</v></c><c s="5"><v>1.5</v></c></row></worksheet>""",
                "xl/styles.xml" to """<styleSheet><numFmts><numFmt numFmtId="164" formatCode="d\-mmm\-yy h:mm"/>
                    <numFmt numFmtId="165" formatCode="[h]:mm"/></numFmts><cellStyleXfs><xf numFmtId="14"/></cellStyleXfs>
                    <cellXfs><xf numFmtId="0"/><xf numFmtId="14"/><xf numFmtId="164"/><xf numFmtId="20"/>
                    <xf numFmtId="3"/><xf numFmtId="165"/></cellXfs></styleSheet>""",
            ),
        ).text
        assertEquals("2026-01-05\t2026-01-05 12:00\t06:00\t46027\t46027\t1.5", read())
        assertTrue(read("""<workbook><workbookPr date1904="1"/></workbook>""").startsWith("2030-01-06"))
    }

    private fun slide(vararg paragraphs: String) =
        "<p:sld><p:txBody>" + paragraphs.joinToString("") { "<a:p><a:r><a:t>$it</a:t></a:r></a:p>" } + "</p:txBody></p:sld>"

    private fun relation(id: String, type: String, target: String) =
        "<Relationship Id=\"$id\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/$type\" Target=\"$target\"/>"

    @Test
    fun slidesComeInShownOrderWithNumbersAndNotes() {
        val read = Documents.pptx(
            zip(
                "ppt/slides/slide1.xml" to slide("Second shown"),
                "ppt/slides/slide2.xml" to slide("First &amp; foremost"),
                "ppt/presentation.xml" to """<p:presentation><p:sldIdLst><p:sldId id="256" r:id="rId3"/><p:sldId id="257" r:id="rId2"/>
                    </p:sldIdLst></p:presentation>""",
                "ppt/_rels/presentation.xml.rels" to
                    "<Relationships>" + relation("rId2", "slide", "slides/slide1.xml") + relation("rId3", "slide", "/ppt/slides/slide2.xml") +
                    "</Relationships>",
                "ppt/slides/_rels/slide2.xml.rels" to
                    "<Relationships>" + relation("rId1", "notesSlide", "../notesSlides/notesSlide1.xml") + "</Relationships>",
                "ppt/notesSlides/notesSlide1.xml" to
                    "<p:notes><a:p><a:r><a:t>Say hello</a:t></a:r></a:p><a:p><a:fld type=\"slidenum\"><a:t>1</a:t></a:fld></a:p></p:notes>",
            ),
        )
        assertEquals("Slide 1\nFirst & foremost\nNotes: Say hello\n\nSlide 2\nSecond shown", read.text)
        assertEquals("", Documents.pptx(zip("ppt/slides/slide1.xml" to "<p:sld/>")).text)
    }

    @Test
    fun lockedAndDamagedDocumentsSayWhy() {
        val ole = byteArrayOf(-48, -49, 17, -32, -95, -79, 26, -31, 0, 0).inputStream()
        assertTrue(Documents.xlsx(ole).problem!!.contains("password"))
        for (damaged in listOf(
            Documents.epub("not an archive".byteInputStream()),
            Documents.office(zip("unrelated.txt" to "x"), Regex("word/document\\.xml")),
            Documents.pptx("".byteInputStream()),
        )) {
            assertTrue(damaged.problem!!.contains("cannot be opened"))
        }
        val odt = Documents.office(
            zip("META-INF/manifest.xml" to "<manifest:encryption-data/>", "content.xml" to "garbage"), Regex("content\\.xml"),
        )
        assertEquals(Documents.LOCKED, odt.problem)
        fun book(uri: String) = Documents.epub(
            zip(
                "META-INF/encryption.xml" to "<encryption><EncryptedData><CipherData><CipherReference URI=\"$uri\"/></CipherData></EncryptedData></encryption>",
                "a.xhtml" to "<html><body><p>Words</p></body></html>",
            ),
        )
        assertEquals(Documents.LOCKED, book("a.xhtml").problem)
        // Obfuscated fonts are not a lock.
        assertEquals("Words", book("fonts/a.otf").text)
    }

    @Test
    fun subtitlesBecomeTimedLines() {
        val srt = "\uFEFF1\r\n00:00:01,500 --> 00:00:03,000\r\n<i>Hello</i> there\r\n\r\n2\r\n01:00:05,000 --> 01:00:07,000\r\n{\\an8}Good &amp; bye\r\n"
        assertEquals("0:01 Hello there\n60:05 Good & bye", Documents.subtitles(srt))
        val vtt = "WEBVTT\n\nNOTE ignored\n\n00:02.000 --> 00:04.000 align:start\none\n\n00:04.000 --> 00:06.000\none\n\n00:06.000 --> 00:07.000\ntwo"
        assertEquals("0:02 one\n0:06 two", Documents.subtitles(vtt))
        assertEquals("", Documents.subtitles("just words"))
    }
}
