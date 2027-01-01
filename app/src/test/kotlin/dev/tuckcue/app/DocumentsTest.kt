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
}
