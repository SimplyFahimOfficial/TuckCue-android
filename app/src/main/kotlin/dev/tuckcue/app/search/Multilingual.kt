package dev.tuckcue.app.search

/**
 * Lets a query in one script find text in another. Each Devanagari or Bengali word is also indexed as a
 * folded romanised "sound key", and queries are expanded with the same key, other spellings and a small
 * synonym table. Pure functions; no model and no dictionary download.
 */
object Multilingual {
    /** Starts a sound key. Private use area: a token character for FTS5 that typed text never contains. */
    const val MARK = '\uE000'

    /** Ends a query term that must match a whole word, not a prefix. Never stored. */
    const val EXACT = '\uE001'

    /** Raise when [indexForms] changes, so existing items are indexed again once. */
    const val INDEX_VERSION = 3

    val INDIC = Regex("[\\u0900-\\u0963\\u0980-\\u09E3\\u09F0\\u09F1]+")

    /**
     * What to append to an item's index entry: the sound keys of its Indic words, and dotted Devanagari words
     * without the dot, which is often left out when typing.
     */
    fun indexForms(text: String): String {
        val keys = LinkedHashSet<String>()
        for (match in INDIC.findAll(text)) {
            val key = key(match.value)
            if (key.length >= 2) keys += "$MARK$key"
            if ('\u093C' in match.value) keys += match.value.replace("\u093C", "")
        }
        return keys.joinToString(" ")
    }

    /** What one typed word should also find. The word itself comes first. */
    fun expand(term: String): List<String> {
        val lower = term.lowercase()
        val out = linkedSetOf(term)
        val stems = stems(lower)
        out += stems
        (listOf(lower) + stems).forEach { word -> SYNONYMS[word.replace("\u093C", "")]?.forEach { if (it != lower) out += "$it$EXACT" } }
        when {
            lower.all { it in 'a'..'z' } && lower.length >= 3 -> key(lower).takeIf { it.length >= 2 }?.let { out += "$MARK$it" }
            INDIC.matches(lower) -> {
                key(lower).takeIf { it.length >= 2 }?.let { out += "$MARK$it" }
                out += spellings(lower).filter { it.length >= 3 }
            }
        }
        return out.toList()
    }

    /** English plurals and common Bengali case endings, as extra forms only. */
    private fun stems(word: String): List<String> = when {
        word.all { it in 'a'..'z' } && word.length > 3 -> listOfNotNull(
            when {
                word.endsWith("ies") -> word.dropLast(3) + "y"
                listOf("oes", "ches", "shes", "sses", "xes").any(word::endsWith) -> word.dropLast(2)
                word.endsWith("s") && !word.endsWith("ss") -> word.dropLast(1)
                else -> null
            },
        )
        else -> listOf("ের", "গুলো", "গুলি", "টা", "টি", "তে", "কে", "র")
            .filter { word.endsWith(it) && word.length - it.length >= 3 }.take(1).map { word.dropLast(it.length) }
    }

    /** True if [word], written in an Indic script, has a sound key that starts with [key]. */
    fun sounds(word: String, key: String): Boolean = key(word).let { if (key.length <= 3) it == key else it.startsWith(key) }

    /** The folded form two spellings of the same sound share: "aloo", "alu", "आलू" and "আলু" are all "alu". */
    fun key(word: String): String {
        var s = if (INDIC.matches(word)) romanise(word) else word.lowercase()
        s = s.replace("chh", "ch").replace("ksh", "kh").replace("kkh", "kh").replace("x", "kh")
            .replace("ee", "i").replace("oo", "u")
        s = collapse(s)
        s = s.replace("ph", "f").replace("sh", "s").replace('z', 'j').replace('q', 'k').replace('w', 'b').replace('v', 'b')
            // Bengali reads the unwritten vowel as "o" where Hindi writes "a".
            .replace('o', 'a')
        return collapse(s)
    }

    private fun collapse(s: String): String = buildString { s.forEach { if (isEmpty() || last() != it) append(it) } }

    /** The usual ways the romanised word is typed in Latin text: kitab, kitaab, aloo. */
    private fun spellings(word: String): List<String> {
        val long = romanise(word)
        val short = long.replace("aa", "a").replace("ii", "i").replace("uu", "u")
        val english = long.replace("aa", "a").replace("ii", "ee").replace("uu", "oo")
        return listOf(short, english, long.replace("ii", "i").replace("uu", "u")).distinct()
    }

    private class Syllable(val consonant: String, var vowel: String?, val inherent: Boolean, var coda: String = "")

    /** Long vowels are written doubled. The unwritten "a" is dropped where Hindi and Bengali do not say it. */
    fun romanise(word: String): String {
        val syllables = mutableListOf<Syllable>()
        for (c in word) {
            val bengali = c >= '\u0980'
            // The two scripts share a layout: Bengali sits 0x80 above Devanagari.
            val base = if (bengali) c - 0x80 else c
            val last = syllables.lastOrNull()
            when {
                c == '\u09CE' -> syllables += Syllable("t", null, false)
                c == '\u09F0' -> syllables += Syllable("r", "a", true)
                c == '\u09F1' -> syllables += Syllable("w", "a", true)
                base in CONSONANTS -> {
                    val sound = when {
                        bengali && base == 'य' -> "j"
                        bengali && base == 'ब' -> "b"
                        else -> CONSONANTS.getValue(base)
                    }
                    // ज्ञ is said "gya".
                    if (base == 'ञ' && last?.consonant == "j" && last.vowel == null) {
                        syllables[syllables.lastIndex] = Syllable("gy", "a", true)
                    } else {
                        syllables += Syllable(sound, "a", true)
                    }
                }
                base in VOWELS -> syllables += Syllable("", VOWELS.getValue(base), false)
                last == null -> Unit
                base in SIGNS -> syllables[syllables.lastIndex] = Syllable(last.consonant, SIGNS.getValue(base), false)
                base == '\u094D' -> syllables[syllables.lastIndex] = Syllable(last.consonant, null, false)
                base == '\u093C' -> {
                    val dotted = when (last.consonant) {
                        "j" -> if (bengali) "y" else "z"
                        "ph" -> "f"
                        "d" -> "r"
                        "dh" -> "rh"
                        else -> last.consonant
                    }
                    syllables[syllables.lastIndex] = Syllable(dotted, last.vowel, last.inherent)
                }
                base == '\u0902' -> last.coda = if (bengali) "ng" else "n"
                base == '\u0901' -> last.coda = if (bengali) "" else "n"
                base == '\u0903' -> last.coda = "h"
            }
        }
        // The final unwritten vowel is silent, except after a joined consonant: "mitra".
        syllables.lastOrNull()?.let {
            if (it.inherent && it.coda.isEmpty() && syllables.size > 1 && syllables[syllables.size - 2].vowel != null) it.vowel = null
        }
        // Inside a word it is silent between two voiced syllables: "kharidna".
        for (i in syllables.size - 2 downTo 1) {
            val s = syllables[i]
            val next = syllables[i + 1]
            if (s.inherent && s.coda.isEmpty() && syllables[i - 1].vowel != null && next.vowel != null && next.consonant.isNotEmpty()) {
                s.vowel = null
            }
        }
        return syllables.joinToString("") { it.consonant + it.vowel.orEmpty() + it.coda }
    }

    private val CONSONANTS: Map<Char, String> = (
        "क k ख kh ग g घ gh ङ ng च ch छ chh ज j झ jh ञ n ट t ठ th ड d ढ dh ण n त t थ th द d ध dh न n " +
            "प p फ ph ब b भ bh म m य y र r ल l ळ l व v श sh ष sh स s ह h"
        ).split(' ').chunked(2).associate { it[0][0] to it[1] }

    private val VOWELS: Map<Char, String> = "अ a आ aa इ i ई ii उ u ऊ uu ऋ ri ऍ e ए e ऐ ai ऑ o ओ o औ au"
        .split(' ').chunked(2).associate { it[0][0] to it[1] }

    private val SIGNS: Map<Char, String> = mapOf(
        '\u093E' to "aa", '\u093F' to "i", '\u0940' to "ii", '\u0941' to "u", '\u0942' to "uu", '\u0943' to "ri",
        '\u0945' to "e", '\u0947' to "e", '\u0948' to "ai", '\u0949' to "o", '\u094B' to "o", '\u094C' to "au",
    )

    /** Everyday words whose translations a sound key cannot connect. Hand written; extend as needed. */
    private val SYNONYMS: Map<String, List<String>> = listOf(
        "potato potatoes aloo alu आलू আলু",
        "tomato tomatoes tamatar टमाटर টমেটো",
        "onion onions pyaz pyaaz प्याज পেঁয়াজ",
        "rice chawal chaawal चावल চাল ভাত",
        "egg eggs anda अंडा ডিম",
        "milk doodh dudh दूध দুধ",
        "recipe recipes रेसिपी রেসিপি",
        "exam exams examination pariksha porikkha परीक्षा পরীক্ষা",
        "payment payments pay fee fees भुगतान फीस শুল্ক ফি পেমেন্ট",
        "bill bills बिल বিল",
        "receipt receipts rasid raseed roshid रसीद রসিদ",
        "book books kitab kitaab किताब পুস্তক বই",
        "film films movie movies फिल्म मूवी সিনেমা চলচ্চিত্র",
        "ticket tickets टिकट টিকিট",
        "chemistry rasayan रसायन রসায়ন",
        "physics bhautiki भौतिकी পদার্থবিজ্ঞান",
        "medicine medicines dawa dawai दवा दवाई ওষুধ",
        "electricity bijli बिजली বিদ্যুৎ",
        "rent kiraya किराया ভাড়া",
        "market bazaar bazar बाजार বাজার",
        "meeting meetings बैठक সভা মিটিং",
        "travel yatra trip trips यात्रा ভ্রমণ",
    ).flatMap { line ->
        val words = line.split(' ').map(::composed)
        words.map { it to words }
    }.toMap()

    /** The same normalisation the index and the query get, which splits letters such as য় into two. */
    private fun composed(word: String) = java.text.Normalizer.normalize(word, java.text.Normalizer.Form.NFKC)
}
