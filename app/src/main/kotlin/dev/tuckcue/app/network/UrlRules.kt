package dev.tuckcue.app.network

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/** Which addresses may be requested, and which links are too sensitive to request on their own. */
object UrlRules {
    /** An `http` link is requested over HTTPS instead; nothing is ever sent in clear text. */
    fun parse(raw: String): HttpUrl? {
        val url = raw.trim().toHttpUrlOrNull() ?: return null
        return if (url.isHttps) url else url.newBuilder().scheme("https").port(if (url.port == 80) 443 else url.port).build()
    }

    /** Why [url] may never be requested, or null. */
    fun unsafe(url: HttpUrl): String? = when {
        !url.isHttps -> "Only HTTPS links are fetched."
        url.username.isNotEmpty() || url.password.isNotEmpty() -> "Links with a user name or password are not fetched."
        url.port != 443 -> "Links to unusual ports are not fetched."
        !publicName(url.host) -> "Local and numeric addresses are not fetched."
        else -> null
    }

    /**
     * A DNS name with a top-level label that starts with a letter, which excludes every spelling of an
     * IP address (`127.1`, `2130706433`, `0x7f.1`, `[::1]`) and single-label local names. Literal
     * addresses must be refused here because the HTTP client never looks them up.
     */
    private fun publicName(host: String): Boolean {
        val name = host.trimEnd('.').lowercase()
        if (':' in name || '.' !in name) return false
        val top = name.substringAfterLast('.')
        if (!top.first().isLetter()) return false
        return LOCAL_SUFFIXES.none { name == it || name.endsWith(".$it") }
    }

    private val LOCAL_SUFFIXES = listOf("localhost", "local", "internal", "intranet", "lan", "home", "home.arpa", "corp", "test", "invalid", "onion")

    /** False for loopback, private, link-local, carrier-grade NAT, multicast and other special ranges. */
    fun isPublicAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress
        ) {
            return false
        }
        val b = address.address.map { it.toInt() and 0xff }
        return when (address) {
            is Inet4Address -> publicV4(b[0], b[1], b[2])
            is Inet6Address -> {
                when {
                    // fc00::/7 unique local, fec0::/10 old site local.
                    b[0] and 0xfe == 0xfc -> false
                    b[0] == 0xfe -> false
                    // Addresses that carry an IPv4 address are judged by it: mapped, NAT64, 6to4.
                    b.subList(0, 10).all { it == 0 } && b[10] == 0xff && b[11] == 0xff -> publicV4(b[12], b[13], b[14])
                    b.subList(0, 12) == listOf(0, 0x64, 0xff, 0x9b, 0, 0, 0, 0, 0, 0, 0, 0) -> publicV4(b[12], b[13], b[14])
                    b[0] == 0x20 && b[1] == 0x02 -> publicV4(b[2], b[3], b[4])
                    // Only global unicast, 2000::/3, is public.
                    else -> b[0] and 0xe0 == 0x20
                }
            }
            else -> false
        }
    }

    private fun publicV4(a: Int, b: Int, c: Int): Boolean = when {
        a == 0 || a == 10 || a == 127 || a >= 224 -> false
        a == 100 && b in 64..127 -> false
        a == 169 && b == 254 -> false
        a == 172 && b in 16..31 -> false
        a == 192 && b == 168 -> false
        a == 192 && b == 0 && (c == 0 || c == 2) -> false
        a == 198 && (b == 18 || b == 19) -> false
        a == 198 && b == 51 && c == 100 -> false
        a == 203 && b == 0 && c == 113 -> false
        else -> true
    }

    private val SECRET_PARAMETERS = Regex(
        "(?i).*token|sig|signature|x-amz-.*|x-goog-.*|key|api_?key|key-pair-id|policy|hmac|jwt|" +
            "auth|code|session(_?id)?|sid|password|passwd|pwd|secret|otp|magic|invite(_?code)?|ticket|sas|sv|se|email|phone",
    )

    /** Hosts whose links are usually private documents, mail, meetings or chats. */
    private val PRIVATE_HOSTS = Regex(
        "(?i)(.*\\.)?(docs\\.google\\.com|drive\\.google\\.com|mail\\.google\\.com|accounts\\.google\\.com|meet\\.google\\.com|" +
            "photos\\.app\\.goo\\.gl|photos\\.google\\.com|sharepoint\\.com|1drv\\.ms|onedrive\\.live\\.com|dropbox\\.com|" +
            "zoom\\.us|teams\\.microsoft\\.com|wa\\.me|chat\\.whatsapp\\.com|web\\.whatsapp\\.com|outlook\\.live\\.com|outlook\\.office\\.com)",
    )

    /** Fetching these can act on the owner's behalf, or they carry a one-time secret. */
    private val ACTION_PATHS = Regex("(?i)(unsubscribe|reset[-_]?password|password[-_]?reset|magic[-_]?link|reset|(verify|confirm)([-_]?email)?|confirmation|activate|logout|signout|delete|invite|joinchat|checkout|payment)(\\.\\w+)?")

    /** Signed, secret-bearing or private-looking links: fetched only when the owner asks for that one link. */
    fun sensitive(url: HttpUrl): Boolean = sensitive(url, 0)

    private fun sensitive(url: HttpUrl, depth: Int): Boolean =
        carried(url).any { depth >= MAX_NESTING || sensitive(it, depth + 1) } ||
            url.username.isNotEmpty() || PRIVATE_HOSTS.matches(url.host.trimEnd('.')) ||
            url.queryParameterNames.any { SECRET_PARAMETERS.matches(it) } ||
            // A whole segment, so an article called "how-to-delete-files" is not mistaken for an action.
            url.pathSegments.any { ACTION_PATHS.matches(it) || secretLike(it) } ||
            url.fragment?.let { Regex("(?i)(access_?token|key|secret)=").containsMatchIn(it) } == true

    /**
     * Links carried inside this one: an embed or redirect wrapper sends the inner link to another site,
     * so it is judged by the same rules. Values encoded more than once are decoded again.
     */
    private fun carried(url: HttpUrl): List<HttpUrl> {
        // A link written unescaped in the path spans several segments, sometimes with "//" collapsed to "/".
        val path = url.pathSegments.joinToString("/")
        val values = (0 until url.querySize).mapNotNull(url::queryParameterValue) + url.pathSegments + listOfNotNull(url.fragment) +
            path + path.replace(COLLAPSED, "$1//")
        return values.mapNotNull { value ->
            var text = value
            repeat(MAX_NESTING) {
                val link = NESTED.find(text)?.value
                if (link != null) return@mapNotNull parse(if (link.startsWith("//")) "https:$link" else link)
                if ('%' !in text) return@mapNotNull null
                text = runCatching { java.net.URLDecoder.decode(text.replace("+", "%2B"), "UTF-8") }.getOrNull() ?: return@mapNotNull null
            }
            null
        }
    }

    private const val MAX_NESTING = 3
    private val COLLAPSED = Regex("(?i)(https?:)/(?!/)")
    private val NESTED = Regex("(?i)(https?:)?//[a-z0-9.-]+\\.[a-z]{2,}[^\\s\"'<>]*")

    /** A long unbroken run mixing cases and digits is a capability, not a title. */
    private fun secretLike(segment: String) = segment.length >= 32 && segment.none { it == '-' || it == '_' || it == '.' || it == '+' || it == ' ' } &&
        segment.any { it.isDigit() } && (
            segment.any { it.isUpperCase() } && segment.any { it.isLowerCase() } ||
                segment.all { it in "0123456789abcdefABCDEF" }
            )

    fun sensitive(url: String): Boolean = parse(url)?.let(::sensitive) ?: true
}
