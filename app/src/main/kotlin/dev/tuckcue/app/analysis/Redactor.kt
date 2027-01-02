package dev.tuckcue.app.analysis

/** [highRisk] is something that should never go out without the owner looking: an ID, card, account or key. */
data class Redaction(val text: String, val found: Map<String, Int>, val highRisk: Boolean)

/**
 * Pattern matching for common identifiers, to help the owner before something is sent. It misses
 * names, addresses in prose, unusual formats and anything identifying by context. It is assistance,
 * never a guarantee.
 */
object Redactor {
    private class Rule(val kind: String, val pattern: Regex, val highRisk: Boolean, val accept: (MatchResult) -> Boolean = { true })

    private const val D = "\\p{Nd}"

    private val RULES = listOf(
        Rule("key or token", Regex("\\b(?:sk|gsk|pk|ghp|gho|xox[abp]|AKIA|AIza)[-_A-Za-z0-9]{12,}|\\beyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]+|\\b[A-Za-z0-9_-]{32,}\\b"), true) {
            val value = it.value
            !value.startsWith("http") && value.any(Char::isDigit) && value.any(Char::isLetter)
        },
        Rule("email", Regex("[\\p{L}\\p{N}._%+-]+@[\\p{L}\\p{N}.-]+\\.\\p{L}{2,}"), false),
        Rule("bank account", Regex("\\b[A-Z]{2}$D{2}(?: ?[A-Z0-9]{4}){3,7}(?: ?[A-Z0-9]{1,3})?\\b"), true),
        Rule("card number", Regex("(?<!$D)$D(?:[ -]?$D){12,18}(?!$D)"), true) { luhn(it.value) },
        Rule("ID number", Regex("(?<!$D[ -]?)$D{4}[ -]$D{4}[ -]$D{4}(?![ -]?$D)"), true),
        Rule("ID number", Regex("\\b[A-Z]{5}$D{4}[A-Z]\\b"), true),
        Rule("ID number", Regex("(?<!$D)$D{3}-$D{2}-$D{4}(?!$D)"), true),
        Rule("ID number", Regex("\\b[A-PR-WY]$D{7}\\b"), true),
        Rule("one-time code", Regex("(?i)\\b(?:otp|one[- ]time (?:code|password)|verification code|pin)\\b[^\\p{Nd}\\n]{0,20}$D{4,8}(?!$D)"), true),
        Rule("account number", Regex("(?i)\\b(?:a/c|acct?|account|iban|ifsc|customer id|policy)\\b[^\\p{Nd}\\n]{0,20}$D{6,20}(?!$D)"), true),
        Rule("location", Regex("(?<![\\p{Nd}.])-?$D{1,2}\\.$D{4,}\\s*[,;]\\s*-?$D{1,3}\\.$D{4,}"), true),
        Rule("phone", Regex("(?<![\\p{L}\\p{Nd}])(?<!$D[ .-])\\+?$D(?:[ ().-]?$D){8,14}(?![ .-]?$D)"), false) {
            // Dates and year ranges are not telephone numbers.
            !Regex("$D{4}-$D{1,2}-$D{1,2}|$D{1,2}[./-]$D{1,2}[./-]$D{2,4}|$D{4}\\s?-\\s?$D{4}").containsMatchIn(it.value) &&
                (it.value.startsWith("+") || it.value.count(Char::isDigit) >= 10)
        },
    )

    private val LINK = Regex("(?i)\\bhttps?://[^\\s<>\"']+")

    /** Any other link: one with "//" after its scheme, or of a scheme that needs none. */
    private val APP_LINK = Regex(
        "(?i)\\b(?:[a-z][a-z0-9+.-]*://|(?:tel|sms|mailto|geo|msteams):)[^\\s<>\"']+",
    )

    /** A link written without its scheme: "www.host.tld" or "host.tld/path". Email addresses are left to their rule. */
    private val BARE_LINK = Regex(
        "(?i)(?<![\\p{L}\\p{N}@._-])(?:www\\.[^\\s<>\"']+|(?!(?:mr|mrs|ms|dr|dept|prof)\\.[\\p{L}\\p{N}-]+/)(?:[\\p{L}\\p{N}-]+\\.)+\\p{L}{2,}(?<!\\.js)(?::\\d+)?/[^\\s<>\"']*)",
    )

    /** [dropLinks] removes whole links of any scheme; otherwise only their query and fragment, which often carry tokens. */
    fun redact(text: String, dropLinks: Boolean = false): Redaction {
        val found = LinkedHashMap<String, Int>()
        var highRisk = false
        var out = if (dropLinks) APP_LINK.replace(text) { "[link]".also { found.merge("link", 1, Int::plus) } } else text
        out = LINK.replace(out) { match ->
            when {
                '?' in match.value || '#' in match.value || '@' in match.value ->
                    match.value.substringBefore('?').substringBefore('#').replace(Regex("//[^/@]*@"), "//")
                        .also { found.merge("link details", 1, Int::plus) }
                else -> match.value
            }
        }
        if (dropLinks) out = BARE_LINK.replace(out) { "[link]".also { found.merge("link", 1, Int::plus) } }
        // Links are set aside so their path digits are not read as numbers.
        val links = mutableListOf<String>()
        out = LINK.replace(out) { links += it.value; "\u0000${links.size - 1}\u0000" }
        for (rule in RULES) {
            out = rule.pattern.replace(out) { match ->
                if (!rule.accept(match)) return@replace match.value
                found.merge(rule.kind, 1, Int::plus)
                if (rule.highRisk) highRisk = true
                "[removed ${rule.kind}]"
            }
        }
        out = Regex("\u0000(\\d+)\u0000").replace(out) { links[it.groupValues[1].toInt()] }
        return Redaction(out, found, highRisk)
    }

    private fun luhn(value: String): Boolean {
        val digits = value.mapNotNull { Character.digit(it, 10).takeIf { d -> d >= 0 } }
        if (digits.size !in 13..19 || digits.all { it == 0 }) return false
        return digits.asReversed().mapIndexed { i, d -> if (i % 2 == 1) (d * 2).let { if (it > 9) it - 9 else it } else d }.sum() % 10 == 0
    }
}
