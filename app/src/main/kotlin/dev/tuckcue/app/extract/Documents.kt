package dev.tuckcue.app.extract

import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URLDecoder
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.zip.ZipInputStream
import kotlin.math.roundToLong

/**
 * Text of EPUB books and Excel workbooks: both are ZIP archives of XML. Every size is bounded, including
 * what has to be decompressed only to be skipped, so a crafted archive cannot expand without limit.
 */
object Documents {
    data class Text(val text: String, val cut: Boolean)

    private const val MAX_TOTAL = 64L shl 20
    private const val MAX_KEPT = 12 shl 20
    private const val MAX_PART = 4 shl 20
    private const val MAX_ENTRIES = 10_000

    /** The wanted parts by name, and whether anything was left out. */
    private fun parts(input: InputStream, wanted: (String) -> Boolean): Pair<Map<String, String>, Boolean> {
        val kept = LinkedHashMap<String, String>()
        var total = 0L
        var held = 0
        var entries = 0
        var cut = false
        val buffer = ByteArray(1 shl 16)
        ZipInputStream(input).use { zip ->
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
        return kept to (cut || total > MAX_TOTAL)
    }

    private fun xml(text: String) = Jsoup.parse(text, "", Parser.xmlParser())

    private fun bounded(text: String, cut: Boolean) =
        Text(text.trim().take(ContentExtractor.MAX_TEXT), cut || text.length > ContentExtractor.MAX_TEXT)

    /** Chapters in the order the book gives them. */
    fun epub(input: InputStream): Text {
        val (parts, cut) = parts(input) { it.substringAfterLast('.').lowercase() in setOf("opf", "xhtml", "html", "htm") }
        val opfName = parts.keys.firstOrNull { it.endsWith(".opf", ignoreCase = true) }
        val pages = parts.filterKeys { !it.endsWith(".opf", ignoreCase = true) }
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
        return bounded(out.toString().replace(Regex("\\n{3,}"), "\n\n"), cut || spine.any { it !in pages })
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
    fun xlsx(input: InputStream): Text {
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
        return bounded(out.toString(), cut)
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
