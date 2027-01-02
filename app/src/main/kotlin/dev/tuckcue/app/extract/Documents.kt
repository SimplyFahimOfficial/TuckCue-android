package dev.tuckcue.app.extract

import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URLDecoder
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.zip.ZipException
import java.util.zip.ZipInputStream
import kotlin.math.roundToLong

/**
 * Text of Office, OpenDocument and EPUB files: all are ZIP archives of XML. Every size is bounded, including
 * what has to be decompressed only to be skipped, so a crafted archive cannot expand without limit.
 */
object Documents {
    /** [problem] says why there is no text, for a file that cannot be opened. */
    data class Text(val text: String, val cut: Boolean, val problem: String? = null)

    const val LOCKED = "Password-protected document. The original is saved."
    private const val LOCKED_OR_OLD = "This document is password-protected or in an old format. The original is saved."
    private const val DAMAGED = "This document cannot be opened; it may be damaged. The original is saved."

    private class Unreadable(reason: String) : Exception(reason)

    /** Runs [read], turning a file that cannot be opened into a [Text] that says so. */
    private fun opening(read: () -> Text): Text = try {
        read()
    } catch (e: Unreadable) {
        Text("", false, e.message)
    } catch (e: ZipException) {
        // Also what a ZIP password gives.
        Text("", false, DAMAGED)
    }

    private const val MAX_TOTAL = 64L shl 20
    private const val MAX_KEPT = 12 shl 20
    private const val MAX_PART = 4 shl 20
    private const val MAX_ENTRIES = 10_000
    private const val ENCRYPTION = "META-INF/encryption.xml"

    /** The wanted parts by name, and whether anything was left out. */
    private fun parts(input: InputStream, wanted: (String) -> Boolean): Pair<Map<String, String>, Boolean> {
        val kept = LinkedHashMap<String, String>()
        var total = 0L
        var held = 0
        var entries = 0
        var cut = false
        val buffer = ByteArray(1 shl 16)
        val source = input.buffered()
        source.mark(OLE.size)
        val head = ByteArray(OLE.size)
        var got = 0
        while (got < head.size) got += source.read(head, got, head.size - got).takeIf { it > 0 } ?: break
        source.reset()
        // An encrypted Office file is not a ZIP but an OLE container, as the pre-2007 formats are.
        if (head.contentEquals(OLE)) throw Unreadable(LOCKED_OR_OLD)
        ZipInputStream(source).use { zip ->
            while (total <= MAX_TOTAL) {
                val entry = zip.nextEntry ?: break
                if (++entries > MAX_ENTRIES) {
                    cut = true
                    break
                }
                val out = if (wanted(entry.name)) ByteArrayOutputStream() else null
                while (total <= MAX_TOTAL) {
                    val read = zip.read(buffer)
                    if (read < 0) break
                    total += read
                    if (out != null) {
                        val room = minOf(MAX_PART - out.size(), MAX_KEPT - held - out.size())
                        if (read > room) cut = true
                        out.write(buffer, 0, read.coerceAtMost(room.coerceAtLeast(0)))
                    }
                }
                if (out != null) {
                    held += out.size()
                    kept[entry.name] = out.toString("UTF-8")
                }
            }
        }
        if (entries == 0) throw Unreadable(DAMAGED)
        // OpenDocument marks each encrypted part in its manifest.
        if (kept["META-INF/manifest.xml"]?.contains("encryption-data") == true) throw Unreadable(LOCKED)
        return kept to (cut || total > MAX_TOTAL)
    }

    private val OLE = intArrayOf(0xD0, 0xCF, 0x11, 0xE0, 0xA1, 0xB1, 0x1A, 0xE1).map(Int::toByte).toByteArray()

    private fun xml(text: String) = Jsoup.parse(text, "", Parser.xmlParser())

    private fun bounded(text: String, cut: Boolean) =
        Text(text.trim().take(ContentExtractor.MAX_TEXT), cut || text.length > ContentExtractor.MAX_TEXT)

    /** Word and OpenDocument: the text of the parts that match, in the archive's order. */
    fun office(input: InputStream, wanted: Regex): Text = opening {
        val (parts, cut) = parts(input) { wanted.matches(it) || it == "META-INF/manifest.xml" }
        val found = parts.filterKeys(wanted::matches)
        if (found.isEmpty()) throw Unreadable(DAMAGED)
        bounded(found.values.joinToString("\n") { ContentExtractor.plainText(it) }, cut)
    }

    /** Slides in the order the presentation gives them, each with its number and speaker notes. */
    fun pptx(input: InputStream): Text = opening {
        val slide = Regex("ppt/slides/slide(\\d+)\\.xml")
        val wanted = Regex("ppt/(presentation\\.xml|_rels/presentation\\.xml\\.rels|(slides|notesSlides)/(_rels/)?\\w+\\.xml(\\.rels)?)")
        val (parts, cut) = parts(input, wanted::matches)
        /** Id, kind and target of each link from [part]. */
        fun links(part: String): List<Triple<String, String, String>> {
            val dir = part.substringBeforeLast('/')
            val rels = parts["$dir/_rels/${part.substringAfterLast('/')}.rels"] ?: return emptyList()
            return xml(rels).getElementsByTag("Relationship").map {
                val target = it.attr("Target")
                Triple(it.attr("Id"), it.attr("Type"), if (target.startsWith('/')) target.drop(1) else resolve(dir, target))
            }
        }
        val targets = links("ppt/presentation.xml").associate { it.first to it.third }
        val listed = parts["ppt/presentation.xml"]?.let { text ->
            xml(text).getElementsByTag("p:sldId").mapNotNull { targets[it.attr("r:id")] }
        }.orEmpty()
        val slides = listed.ifEmpty {
            parts.keys.mapNotNull { name -> slide.matchEntire(name)?.let { it.groupValues[1].toInt() to name } }
                .sortedBy { it.first }.map { it.second }
        }
        if (slides.isEmpty()) throw Unreadable(DAMAGED)
        fun paragraphs(part: String?): String {
            val document = parts[part]?.let(::xml) ?: return ""
            // Slide numbers and dates are fields the program fills in, not words of the owner's.
            document.getElementsByTag("a:fld").remove()
            return document.getElementsByTag("a:p")
                .map { p ->
                    p.allElements.filter { it.tagName() == "a:t" || it.tagName() == "a:br" }
                        .joinToString("") { if (it.tagName() == "a:br") "\n" else it.wholeText() }.trim()
                }
                .filter { it.isNotEmpty() }.joinToString("\n")
        }
        val out = StringBuilder()
        var words = false
        for ((index, name) in slides.withIndex()) {
            if (out.length > ContentExtractor.MAX_TEXT) break
            val body = paragraphs(name)
            val notes = paragraphs(links(name).firstOrNull { it.second.endsWith("/notesSlide") }?.third)
            words = words || body.isNotEmpty() || notes.isNotEmpty()
            out.appendLine("Slide ${index + 1}")
            if (body.isNotEmpty()) out.appendLine(body)
            if (notes.isNotEmpty()) out.appendLine("Notes: $notes")
            out.appendLine()
        }
        // Numbers alone are not text.
        bounded(if (words) out.toString() else "", cut || slides.any { it !in parts })
    }

    private val SUBTITLE_TYPES = setOf("application/x-subrip", "application/srt", "text/srt", "text/vtt")

    fun isSubtitles(mime: String?, name: String) =
        mime?.lowercase() in SUBTITLE_TYPES || name.substringAfterLast('.', "").lowercase() in setOf("srt", "vtt")

    /** SubRip and WebVTT: each caption on a line, led by the time it appears. */
    fun subtitles(text: String): String {
        val clock = "(?:(\\d+):)?(\\d{1,2}):(\\d{2})[.,](\\d{1,3})"
        val time = Regex("$clock\\s*-->(?:\\s*$clock)?")
        /** The time in the four groups from [first], in milliseconds. */
        fun MatchResult.at(first: Int): Long? {
            val (hours, minutes, seconds, fraction) = groupValues.subList(first, first + 4)
            if (minutes.isEmpty()) return null
            return ((hours.toLongOrNull() ?: 0) * 3600 + minutes.toInt() * 60 + seconds.toInt()) * 1000 + fraction.padEnd(3, '0').toInt()
        }
        val out = mutableListOf<String>()
        var previous = ""
        var previousEnd = 0L
        for (block in text.removePrefix("\uFEFF").replace("\r", "").split(Regex("\n[ \t]*\n"))) {
            val lines = block.split('\n')
            val at = lines.indexOfFirst { time.containsMatchIn(it) }
            if (at < 0) continue
            val cue = time.find(lines[at])!!
            val start = cue.at(1)!!
            val said = lines.drop(at + 1).joinToString(" ") { it.replace(Regex("<[^>]*>|\\{\\\\[^}]*\\}"), "").trim() }
                .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " ").trim()
            if (said.isEmpty()) continue
            // Rolling captions repeat the line before while it is still up; said again later, it is a new line.
            val repeat = said == previous && start <= previousEnd
            previous = said
            previousEnd = cue.at(5) ?: start
            if (repeat) continue
            val total = start / 1000
            out += "%d:%02d %s".format(Locale.ROOT, total / 60, total % 60, said)
        }
        return out.joinToString("\n")
    }

    /** Chapters in the order the book gives them. */
    fun epub(input: InputStream): Text = opening {
        val (parts, cut) = parts(input) {
            it == ENCRYPTION || it.substringAfterLast('.').lowercase() in setOf("opf", "xhtml", "html", "htm")
        }
        // Obfuscated fonts are listed too; only an encrypted page or index means the words are locked.
        if (parts[ENCRYPTION]?.let { xml(it) }?.allElements?.any {
                it.tagName().endsWith("CipherReference") &&
                    it.attr("URI").substringAfterLast('.').lowercase() in setOf("opf", "xhtml", "html", "htm")
            } == true
        ) {
            throw Unreadable(LOCKED)
        }
        val opfName = parts.keys.firstOrNull { it.endsWith(".opf", ignoreCase = true) }
        val pages = parts.filterKeys { it != ENCRYPTION && !it.endsWith(".opf", ignoreCase = true) }
        val spine = opfName?.let { name ->
            val opf = xml(parts.getValue(name))
            val dir = name.substringBeforeLast('/', "")
            val files = opf.getElementsByTag("item").associate { it.attr("id") to it.attr("href") }
            opf.getElementsByTag("itemref").mapNotNull { files[it.attr("idref")] }.map { href ->
                resolve(dir, runCatching { URLDecoder.decode(href.replace("+", "%2B"), "UTF-8") }.getOrDefault(href))
            }
        }.orEmpty()
        val order = spine.filter { it in pages }.distinct().ifEmpty { pages.keys.toList() }
        val out = StringBuilder()
        for (name in order) {
            if (out.length > ContentExtractor.MAX_TEXT) break
            out.appendLine(htmlText(pages.getValue(name))).appendLine()
        }
        // A spine entry that did not fit is missing text.
        bounded(out.toString().replace(Regex("\\n{3,}"), "\n\n"), cut || spine.any { it !in pages })
    }

    private fun resolve(dir: String, href: String): String {
        val path = ArrayDeque<String>()
        for (part in "$dir/${href.substringBefore('#')}".split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> path.removeLastOrNull()
                else -> path.addLast(part)
            }
        }
        return path.joinToString("/")
    }

    private fun htmlText(html: String): String {
        val page = Jsoup.parse(html.replace(Regex("(?i)</(p|h[1-6]|li|div|tr|blockquote)>|<br\\s*/?>"), "$0\n"))
        page.select("script, style, head").remove()
        return page.body().wholeText().lineSequence().map { it.replace(Regex("[ \\t\\u00a0]+"), " ").trim() }
            .filter { it.isNotEmpty() }.joinToString("\n")
    }

    /** One line a row, cells separated by tabs. Formulas are read as their stored result, dates as dates. */
    fun xlsx(input: InputStream): Text = opening {
        val sheet = Regex("xl/worksheets/sheet(\\d+)\\.xml")
        val (parts, cut) = parts(input) {
            it == "xl/sharedStrings.xml" || it == "xl/styles.xml" || it == "xl/workbook.xml" || sheet.matches(it)
        }
        val shared = parts["xl/sharedStrings.xml"]?.let { text ->
            xml(text).getElementsByTag("si").map { entry -> entry.getElementsByTag("t").joinToString("") { it.wholeText() } }
        }.orEmpty()
        // A date is stored as a day count; only the cell's style says it is one.
        val styles = parts["xl/styles.xml"]?.let(::xml)
        val custom = styles?.getElementsByTag("numFmt")?.associate { it.attr("numFmtId") to it.attr("formatCode") }.orEmpty()
        val dates = styles?.getElementsByTag("cellXfs")?.firstOrNull()?.getElementsByTag("xf")
            ?.map { datePattern(it.attr("numFmtId"), custom[it.attr("numFmtId")]) }.orEmpty()
        val from1904 = parts["xl/workbook.xml"]?.let(::xml)?.getElementsByTag("workbookPr")?.firstOrNull()
            ?.attr("date1904") in setOf("1", "true")
        val out = StringBuilder()
        val sheets = parts.keys.mapNotNull { name -> sheet.matchEntire(name)?.let { it.groupValues[1].toInt() to name } }.sortedBy { it.first }
        for ((_, name) in sheets) {
            if (out.length > ContentExtractor.MAX_TEXT) break
            for (row in xml(parts.getValue(name)).getElementsByTag("row")) {
                val cells = row.getElementsByTag("c").mapNotNull { cell ->
                    val value = cell.getElementsByTag("v").firstOrNull()?.wholeText()
                    when (cell.attr("t")) {
                        "s" -> value?.toIntOrNull()?.let(shared::getOrNull)
                        "inlineStr" -> cell.getElementsByTag("t").joinToString("") { it.wholeText() }
                        "", "n" -> cell.attr("s").toIntOrNull()?.let(dates::getOrNull)
                            ?.let { pattern -> value?.toDoubleOrNull()?.let { date(it, pattern, from1904) } } ?: value
                        else -> value
                    }?.replace(Regex("\\s+"), " ")?.trim()?.takeIf { it.isNotEmpty() }
                }
                if (cells.isNotEmpty()) out.appendLine(cells.joinToString("\t"))
                if (out.length > ContentExtractor.MAX_TEXT) break
            }
        }
        bounded(out.toString(), cut)
    }

    /** How to show a number in this format, or null if it is not a date or a time of day. */
    private fun datePattern(id: String, code: String?): String? {
        val day: Boolean
        val time: Boolean
        if (code == null) {
            val builtIn = id.toIntOrNull() ?: return null
            day = builtIn in 14..17 || builtIn == 22 || builtIn in 27..36 || builtIn in 50..58
            time = builtIn in 18..22
        } else {
            val bare = code.replace(Regex("\"[^\"]*\"|\\\\.|_.|\\*."), "").lowercase()
            // "[h]:mm" counts elapsed hours, which is not a time of day.
            if (Regex("\\[[hms]+\\]").containsMatchIn(bare)) return null
            val letters = bare.replace(Regex("\\[[^\\]]*\\]"), "")
            time = letters.any { it == 'h' || it == 's' }
            // "m" is a month unless it stands beside hours or seconds.
            day = letters.any { it == 'y' || it == 'd' } || !time && 'm' in letters
        }
        return listOfNotNull("yyyy-MM-dd".takeIf { day }, "HH:mm".takeIf { time }).joinToString(" ").ifEmpty { null }
    }

    private fun date(serial: Double, pattern: String, from1904: Boolean): String? {
        if (serial !in 0.0..2_958_465.0) return null
        val start = when {
            from1904 -> LocalDate.of(1904, 1, 1)
            // Excel counts a 29 February 1900 that never was, so days before it are one off.
            serial < 60 -> LocalDate.of(1899, 12, 31)
            else -> LocalDate.of(1899, 12, 30)
        }
        return start.atStartOfDay().plusSeconds((serial * 86_400).roundToLong()).format(DateTimeFormatter.ofPattern(pattern, Locale.ROOT))
    }
}
