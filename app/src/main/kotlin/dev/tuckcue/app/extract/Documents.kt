package dev.tuckcue.app.extract

import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URLDecoder
import java.util.zip.ZipInputStream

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

    /** One line a row, cells separated by tabs. Formulas are read as their stored result. */
    fun xlsx(input: InputStream): Text {
        val sheet = Regex("xl/worksheets/sheet(\\d+)\\.xml")
        val (parts, cut) = parts(input) { it == "xl/sharedStrings.xml" || sheet.matches(it) }
        val shared = parts["xl/sharedStrings.xml"]?.let { text ->
            xml(text).getElementsByTag("si").map { entry -> entry.getElementsByTag("t").joinToString("") { it.wholeText() } }
        }.orEmpty()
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
                        else -> value
                    }?.replace(Regex("\\s+"), " ")?.trim()?.takeIf { it.isNotEmpty() }
                }
                if (cells.isNotEmpty()) out.appendLine(cells.joinToString("\t"))
                if (out.length > ContentExtractor.MAX_TEXT) break
            }
        }
        return bounded(out.toString(), cut)
    }
}
