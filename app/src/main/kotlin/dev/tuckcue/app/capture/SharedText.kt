package dev.tuckcue.app.capture

import java.net.URI

/** Pure helpers for shared text. A URL is only ever a bookmark here; nothing is fetched. */
object SharedText {
    private val URL = Regex("(?i)\\bhttps?://[^\\s<>\"']+")
    private val TRACKING = Regex("(?i)utm_.*|igsh|igshid|fbclid|gclid|mc_cid|mc_eid|ref_src")
    // `si` is a share tracker on these hosts only; elsewhere it may select content.
    private val SI_HOSTS = Regex("(?i)(.*\\.)?(youtu\\.be|youtube\\.com|spotify\\.com)")

    fun urls(text: String): List<String> = URL.findAll(text)
        .map { match ->
            var url = match.value.trimEnd('.', ',', ';', ':', '!', '?', '।')
            // Drop a closing bracket that belongs to the sentence, not the URL.
            while (url.endsWith(')') && url.count { it == ')' } > url.count { it == '(' }) url = url.dropLast(1)
            url
        }
        .filter { runCatching { URI(it).host != null || URI(it).rawAuthority != null }.getOrDefault(false) }
        .distinct()
        .toList()

    /**
     * For duplicate detection only; the original URL is stored and never rewritten. Only changes that
     * cannot name a different resource are made: scheme and host case, an empty path as "/", and
     * removing known tracking parameters. Paths, slashes, percent-encoding, parameter order and
     * repeats stay exactly as written, so links that might differ are kept apart.
     */
    fun comparisonUrl(url: String): String = runCatching {
        val uri = URI(url)
        val authority = uri.rawAuthority ?: return@runCatching url
        // User info is case-sensitive; only what follows it is not. java.net.URI gives no host for
        // names it rejects, such as ones with "_", so the authority is split here instead.
        val at = authority.lastIndexOf('@')
        val hostAndPort = authority.substring(at + 1).lowercase()
        val dropSi = SI_HOSTS.matches(uri.host ?: hostAndPort.substringBefore(':'))
        val query = uri.rawQuery?.split('&')?.filterNot {
            val name = it.substringBefore('=')
            TRACKING.matches(name) || (dropSi && name == "si")
        }
        buildString {
            append(uri.scheme.lowercase()).append("://")
            append(authority, 0, at + 1).append(hostAndPort)
            append(uri.rawPath.orEmpty().ifEmpty { "/" })
            // An empty query is kept apart from no query; one left empty by removed trackers is not.
            when {
                query == null -> Unit
                query.isEmpty() || query.all(String::isEmpty) -> if (uri.rawQuery.isEmpty()) append('?')
                else -> append('?').append(query.joinToString("&"))
            }
            uri.rawFragment?.let { append('#').append(it) }
        }
    }.getOrDefault(url)

    fun title(text: String, subject: String?): String {
        subject?.trim()?.takeIf { it.isNotEmpty() }?.let { return it.take(120) }
        val line = text.lineSequence().map { URL.replace(it, "").trim() }.firstOrNull { it.isNotEmpty() }
        if (line != null) return line.take(120)
        return urls(text).firstOrNull()?.let { runCatching { URI(it).host }.getOrNull() } ?: "Text"
    }
}
