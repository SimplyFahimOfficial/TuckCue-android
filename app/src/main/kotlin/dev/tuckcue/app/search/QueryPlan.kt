package dev.tuckcue.app.search

import dev.tuckcue.app.assistant.Interpreter
import dev.tuckcue.app.extract.LocalAnalyzer
import dev.tuckcue.app.storage.SearchAlias
import kotlin.math.ln

/**
 * One thing asked for, and the ways an item may say it. [direct] holds the typed words, their other forms,
 * translations and synonyms; [related] holds narrower words. Both are terms for [SearchQuery.matchExpression].
 * A [light] word is required first and dropped only when nothing has every word.
 */
data class Group(
    val typed: String,
    val direct: List<String>,
    val related: List<String> = emptyList(),
    val light: Boolean = false,
    /** Quoted: these words, in this order, and nothing in their place. */
    val literal: Boolean = false,
) {
    val all get() = direct + related
}

object QueryPlan {
    /** Most synonyms and narrower words searched for one group, which bounds the size of the match expression. */
    const val MAX_SAME = 24
    const val MAX_NARROWER = 64

    /** Too common to require of a long question, but "will" may be the document and "May" the month. */
    val SOFT = setOf("will", "may")

    /** Groups the words of a query: known phrases become one group, words that carry nothing are dropped. */
    fun of(terms: List<String>, quoted: Set<String> = emptySet()): List<Group> {
        val folded = terms.map(Lexicon::fold)
        val groups = mutableListOf<Group>()
        val empty = mutableListOf<String>()
        var i = 0
        while (i < terms.size) {
            // A quoted word or phrase; only a phrase arrives with spaces.
            if (terms[i] in quoted || ' ' in terms[i]) {
                groups += Group(terms[i], listOf(terms[i].lowercase() + Multilingual.EXACT), literal = true)
                i++
                continue
            }
            val length = (minOf(Lexicon.LONGEST, terms.size - i) downTo 2).firstOrNull { n ->
                terms.subList(i, i + n).none { ' ' in it || it in quoted } && lookup(folded.subList(i, i + n).joinToString(" ")) != null
            }
            if (length != null) {
                groups += phrase(terms.subList(i, i + length))
                i += length
                continue
            }
            // In a sentence a word the lexicon knows is a finished word: "car" is not "card".
            when {
                folded[i] in SOFT -> groups += word(terms[i], whole = true).copy(light = true)
                folded[i] in Interpreter.STOPWORDS || folded[i] in Lexicon.ASKING -> empty += terms[i]
                else -> groups += word(terms[i], whole = terms.size > 1)
            }
            i++
        }
        // A query made only of such words still searches for them.
        return groups.ifEmpty { empty.map(::word) }.distinctBy { it.typed.lowercase() }
    }

    private val NOT_WORD = Regex("[^\\p{L}\\p{M}\\p{N}]+")
    private const val MAX_OWN = 12

    /** What the owner typed as a [SearchAlias]; null unless [word] is one word and [others] names something else. */
    fun alias(word: String, others: String): SearchAlias? {
        val key = Lexicon.fold(word.trim())
        if (key.isEmpty() || NOT_WORD.containsMatchIn(key)) return null
        val rest = others.split(',').map { it.trim().replace(Regex("\\s+"), " ").take(60) }
            .filter { other -> other.any(Char::isLetterOrDigit) && Lexicon.fold(other) != key }.distinct().take(MAX_OWN)
        return if (rest.isEmpty()) null else SearchAlias(key, rest.joinToString(", "))
    }

    /** [groups] also finding, as whole words, what the owner says a typed word stands for. Quoted words stay as typed. */
    fun aliased(groups: List<Group>, aliases: List<SearchAlias>): List<Group> {
        val own = aliases.associate { it.word to it.others }
        return groups.map { group ->
            val others = own[Lexicon.fold(group.typed)]?.takeUnless { group.literal } ?: return@map group
            val terms = others.split(',').map { LocalAnalyzer.normalize(it.trim()).lowercase() + Multilingual.EXACT }
            group.copy(direct = (group.direct + terms).distinct())
        }
    }

    /** The groups an item must match; all of them if every one is light. */
    fun required(groups: List<Group>) = groups.filterNot { it.light }.ifEmpty { groups }

    fun word(term: String, whole: Boolean = false): Group {
        val folded = Lexicon.fold(term)
        val direct = LinkedHashSet(Multilingual.expand(term))
        Morphology.forms(folded).forEach { direct += it + Multilingual.EXACT }
        val key = lookup(folded)
        val same = key?.let(Lexicon::sameAs).orEmpty().take(MAX_SAME)
        if (whole && key != null && direct.remove(term)) direct += term + Multilingual.EXACT
        // A short English word such as "pet" must not be read by sound as the Hindi for stomach.
        if (key != null && folded.length <= 3 && Lexicon.narrowerThan(key).isNotEmpty()) {
            direct.removeAll { it.startsWith(Multilingual.MARK) }
        }
        same.forEach { direct += variants(it) }
        return Group(term, uncovered(direct), related(listOfNotNull(key) + same, direct), folded in Lexicon.LIGHT)
    }

    /**
     * Every way of saying [words] that a search leaves out: translations, narrower words and plurals, all as
     * whole words so that leaving out "egg" does not leave out "eggplant".
     */
    fun excluded(words: String): List<String> {
        val parts = words.split(' ')
        val group = if (parts.size == 1) word(words) else of(parts).singleOrNull() ?: Group(words, listOf(words))
        return (group.all + words + "${words}s" + "${words}es")
            .map { it.removeSuffix(Multilingual.EXACT.toString()) }
            .flatMap(::inflected).distinct().map { it + Multilingual.EXACT }
    }

    /** An Indic word with its plural and case endings; "अंडा" is also "अंडे". */
    private fun inflected(word: String): List<String> = when {
        !Multilingual.INDIC.matches(word) -> listOf(word)
        word[0] >= '\u0980' -> listOf("", "র", "ের", "টা", "টি", "তে", "কে", "গুলো", "গুলি").map { word + it }
        word.endsWith('ा') -> listOf(word, word.dropLast(1) + "े", word.dropLast(1) + "ों")
        word.endsWith('ी') -> listOf(word) + listOf("ियां", "ियाँ", "ियों").map { word.dropLast(1) + it }
        else -> listOf(word, word + "ें", word + "ों")
    }

    private fun phrase(words: List<String>): Group {
        val typed = words.joinToString(" ")
        val key = lookup(Lexicon.fold(typed))!!
        val same = Lexicon.sameAs(key).take(MAX_SAME)
        val direct = LinkedHashSet<String>()
        direct += variants(Lexicon.fold(typed))
        (listOf(key) + same).forEach { direct += variants(it) }
        return Group(typed, uncovered(direct), related(listOf(key) + same, direct))
    }

    /** [terms] without those a prefix term among them already finds. */
    private fun uncovered(terms: Set<String>): List<String> {
        val prefixes = terms.filter { Multilingual.EXACT !in it && ' ' !in it && Multilingual.MARK !in it }.map { it.lowercase() }
        return terms.filter { term ->
            val word = term.removeSuffix(Multilingual.EXACT.toString()).lowercase()
            ' ' in word || prefixes.none { word.startsWith(it) && (word != it || Multilingual.EXACT in term) }
        }
    }

    private fun related(keys: List<String>, direct: Set<String>): List<String> =
        keys.flatMap(Lexicon::narrowerThan).distinct().take(MAX_NARROWER).flatMap(::variants).distinct() - direct

    /** [phrase] as the lexicon knows it, trying the singular of its last word. */
    private fun lookup(phrase: String): String? {
        // Typed "A/C" means the appliance too, but "ac" must not find a bank's "A/c".
        if (phrase == "a c") return "ac"
        if (Lexicon.knows(phrase)) return phrase
        val head = phrase.substringBeforeLast(' ', "")
        val last = phrase.substringAfterLast(' ')
        val bases = Morphology.bases(last) + Multilingual.expand(last).filter { Multilingual.INDIC.matches(it) }
        return bases.map { if (head.isEmpty()) it else "$head $it" }.firstOrNull(Lexicon::knows)
    }

    /** A lexicon word as search terms: whole words and plurals, but Indic words keep their case endings. */
    private fun variants(word: String): List<String> {
        val exact = Multilingual.EXACT
        if (word.any { it >= '\u0900' }) return listOf(if (word.length >= 3 && word !in Lexicon.WHOLE) word else "$word$exact")
        val plural = when {
            word.length < 3 -> emptyList()
            word.endsWith("y") && word[word.length - 2] !in "aeiou" -> listOf(word.dropLast(1) + "ies")
            else -> listOf(word + "s", word + "es")
        }
        return (listOf(word) + plural).map { "$it$exact" }
    }
}

/** Just enough English word endings to join "servicing" with "service" and "renewal" with "renew". */
object Morphology {
    /** Cutting these gives a different word: "wed", "even", "ear". */
    private val WHOLE_WORDS = setOf("wedding", "evening", "earring", "ceiling", "pudding", "herring", "nothing", "during", "several", "general")

    /** [word] and what it may be an inflection of, most likely first. */
    fun bases(word: String): List<String> {
        if (word.length < 4 || !word.all { it in 'a'..'z' }) return listOf(word)
        val single = word.removeSuffix("s")
        if (single in WHOLE_WORDS) return listOf(word, single).distinct()
        val out = linkedSetOf(word)
        fun cut(suffix: String, minimum: Int, andE: Boolean) {
            if (word.length < minimum || !word.endsWith(suffix)) return
            val stem = word.dropLast(suffix.length)
            out += stem
            if (andE) out += stem + "e"
            if (stem.length > 3 && stem.last() == stem[stem.length - 2] && stem.last() !in "aeioulsz") out += stem.dropLast(1)
        }
        if (word.endsWith("ies")) out += word.dropLast(3) + "y"
        if (listOf("ches", "shes", "sses", "xes", "oes").any(word::endsWith)) out += word.dropLast(2)
        if (word.endsWith("s") && !word.endsWith("ss")) out += word.dropLast(1)
        cut("ing", 6, true)
        cut("ed", 5, true)
        cut("al", 7, true)
        cut("ation", 8, true)
        cut("ly", 6, false)
        return out.toList()
    }

    /** Every other form worth looking for; empty for words this cannot safely change. */
    fun forms(word: String): List<String> {
        if (word.length < 4 || !word.all { it in 'a'..'z' }) return emptyList()
        return bases(word).filter { it.length >= 3 }.flatMap { base ->
            val ing = (if (base.endsWith("e")) base.dropLast(1) else base) + "ing"
            listOf(base, base + "s", base + "es", base + "ed", base + "d", ing, base + "al", base + "ly")
        }.distinct() - word
    }
}

/** Which items to offer when none has everything asked for. */
object Ranker {
    /**
     * [hits] holds, for each required group, the items matching it, among [total] items. An item is offered
     * when the groups it matches carry most of the weight, a rare word weighing more than a common one. A
     * word found nowhere weighs the most, so "sushi recipe" does not become every recipe.
     */
    fun closest(hits: List<Set<Long>>, total: Int): List<Long> {
        val weights = hits.map { ln((total + 1) / (it.size + 0.5)).coerceAtLeast(0.2) }
        val whole = weights.sum()
        return hits.flatten().distinct().mapNotNull { id ->
            var covered = 0.0
            var unknown = false
            hits.forEachIndexed { i, set ->
                if (id in set) covered += weights[i] else if (set.isEmpty()) unknown = true
            }
            val share = covered / whole
            if (share >= if (unknown) UNKNOWN_SHARE else SHARE) id to share else null
        }.sortedWith(compareByDescending<Pair<Long, Double>> { it.second }.thenByDescending { it.first }).map { it.first }
    }

    private val NOT_WORD = Regex("[^\\p{L}\\p{M}\\p{N}]+")
    private const val SHARE = 0.6
    private const val UNKNOWN_SHARE = 0.75

    /** How many of [groups] the title or tags say. */
    fun titleHits(title: String, groups: List<Group>): Int {
        val folded = Lexicon.fold(title)
        val words = folded.split(NOT_WORD).filter { it.isNotEmpty() }
        return groups.count { group ->
            group.all.any { term ->
                val word = term.removeSuffix(Multilingual.EXACT.toString()).lowercase()
                val whole = word.length != term.length
                when {
                    word.startsWith(Multilingual.MARK) -> words.any { Multilingual.INDIC.matches(it) && Multilingual.sounds(it, word.substring(1)) }
                    ' ' in word -> " $folded ".contains(" $word ")
                    else -> words.any { if (whole) it == word else it.startsWith(word) }
                }
            }
        }
    }
}
