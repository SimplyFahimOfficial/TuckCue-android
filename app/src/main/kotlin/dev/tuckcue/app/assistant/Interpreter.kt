package dev.tuckcue.app.assistant

import dev.tuckcue.app.extract.LocalAnalyzer
import dev.tuckcue.app.search.SearchQuery
import dev.tuckcue.app.storage.EntryType
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.Tags
import java.math.BigDecimal
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters
import java.util.Locale

enum class Intent { FIND, COUNT, RANDOM, SUMMARIZE }

enum class Progress(val label: String) { NOT_DONE("not finished"), DONE("finished"), ACTIVE("started"), WANT("wanted") }

/** Both ends are included; null is open. */
data class Days(
    val from: Long?,
    val to: Long?,
    val words: String,
    /** "not last week": every day but these. */
    val outside: Boolean = false,
) {
    fun describe(): String {
        fun show(day: Long) = LocalDate.ofEpochDay(day).format(DAY)
        val range = when {
            from == null -> "up to ${show(to!!)}"
            to == null -> "from ${show(from)}"
            from == to -> show(from)
            else -> "${show(from)} to ${show(to)}"
        }
        return "${if (outside) "not " else ""}$words ($range)"
    }

    private companion object {
        val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH)
    }
}

/** One filter the owner can see and take away. [index] tells apart several words or tags. */
data class Chip(val type: Type, val label: String, val index: Int = 0) {
    enum class Type { TERM, WITHOUT, KIND, ENTRY, PROGRESS, SAVED, DUE, COMPLETED, DEADLINE, MIN, MAX, MIN_RUNTIME, MAX_RUNTIME, TAG, COLLECTION, SCOPE, NEWEST }
}

/** What a question was understood to ask for. */
data class Request(
    val terms: List<String> = emptyList(),
    /** Items saying any of these are left out. */
    val without: List<String> = emptyList(),
    val kinds: Set<Kind> = emptySet(),
    val entryType: EntryType? = null,
    val progress: Progress? = null,
    /** "unwatched" or "unread" without saying of what. */
    val media: Set<EntryType> = emptySet(),
    val saved: Days? = null,
    val due: Days? = null,
    /** When a finished task was finished. */
    val completed: Days? = null,
    val deadline: Boolean = false,
    val minAmount: Long? = null,
    val maxAmount: Long? = null,
    val currency: String = "INR",
    val tags: List<String> = emptyList(),
    /** The [terms] that were typed in quotes. */
    val quoted: Set<String> = emptySet(),
    /** "this collection": the one chosen on screen. */
    val thisCollection: Boolean = false,
    val collectionName: String? = null,
    val intent: Intent = Intent.FIND,
    /** Narrows the previous question. */
    val followUp: Boolean = false,
    /** "latest": newest first instead of best match first. */
    val newest: Boolean = false,
    /** Running time of a film or series, in minutes. */
    val minRuntime: Int? = null,
    val maxRuntime: Int? = null,
    /** Items the owner picked to ask about; nothing else is read. */
    val only: List<Long> = emptyList(),
) {
    val hasFilters get() = chips().isNotEmpty()

    fun chips(): List<Chip> = buildList {
        terms.forEachIndexed { i, term -> add(Chip(Chip.Type.TERM, "words: $term", i)) }
        without.forEachIndexed { i, word -> add(Chip(Chip.Type.WITHOUT, "without: $word", i)) }
        if (kinds.isNotEmpty()) add(Chip(Chip.Type.KIND, "type: " + kinds.joinToString(" or ") { it.name.lowercase() }))
        entryType?.let { add(Chip(Chip.Type.ENTRY, it.label.lowercase())) }
        progress?.let { add(Chip(Chip.Type.PROGRESS, it.label)) }
        saved?.let { add(Chip(Chip.Type.SAVED, "saved " + it.describe())) }
        due?.let { add(Chip(Chip.Type.DUE, "due " + it.describe())) }
        completed?.let { add(Chip(Chip.Type.COMPLETED, "finished " + it.describe())) }
        if (deadline) add(Chip(Chip.Type.DEADLINE, "has a date or deadline"))
        minAmount?.let { add(Chip(Chip.Type.MIN, "at least ${major(it)} $currency")) }
        maxAmount?.let { add(Chip(Chip.Type.MAX, "at most ${major(it)} $currency")) }
        minRuntime?.let { add(Chip(Chip.Type.MIN_RUNTIME, "running at least $it min")) }
        maxRuntime?.let { add(Chip(Chip.Type.MAX_RUNTIME, "running at most $it min")) }
        tags.forEachIndexed { i, tag -> add(Chip(Chip.Type.TAG, "#$tag", i)) }
        if (only.isNotEmpty()) add(Chip(Chip.Type.SCOPE, if (only.size == 1) "in the chosen item" else "in ${only.size} chosen items"))
        if (thisCollection) add(Chip(Chip.Type.COLLECTION, "in the chosen collection"))
        collectionName?.let { add(Chip(Chip.Type.COLLECTION, "in collection $it")) }
        if (newest) add(Chip(Chip.Type.NEWEST, "newest first"))
    }

    fun without(chip: Chip): Request = when (chip.type) {
        Chip.Type.TERM -> copy(terms = terms.filterIndexed { i, _ -> i != chip.index })
        Chip.Type.WITHOUT -> copy(without = without.filterIndexed { i, _ -> i != chip.index })
        Chip.Type.KIND -> copy(kinds = emptySet())
        Chip.Type.ENTRY -> copy(entryType = null)
        Chip.Type.PROGRESS -> copy(progress = null, media = emptySet())
        Chip.Type.SAVED -> copy(saved = null)
        Chip.Type.DUE -> copy(due = null)
        Chip.Type.COMPLETED -> copy(completed = null)
        Chip.Type.DEADLINE -> copy(deadline = false)
        Chip.Type.MIN -> copy(minAmount = null)
        Chip.Type.MAX -> copy(maxAmount = null)
        Chip.Type.TAG -> copy(tags = tags.filterIndexed { i, _ -> i != chip.index })
        Chip.Type.COLLECTION -> copy(thisCollection = false, collectionName = null)
        Chip.Type.NEWEST -> copy(newest = false)
        Chip.Type.MIN_RUNTIME -> copy(minRuntime = null)
        Chip.Type.MAX_RUNTIME -> copy(maxRuntime = null)
        Chip.Type.SCOPE -> copy(only = emptyList())
    }

    private fun major(minor: Long) = if (minor == 0L) "0" else BigDecimal.valueOf(minor, 2).stripTrailingZeros().toPlainString()

    /** This follow-up applied on top of [previous]: what it names replaces, the rest stays. */
    fun narrowing(previous: Request) = copy(
        terms = (previous.terms + terms).distinct(),
        quoted = previous.quoted + quoted,
        without = (previous.without + without).distinct(),
        kinds = kinds.ifEmpty { previous.kinds },
        entryType = entryType ?: previous.entryType,
        progress = progress ?: previous.progress,
        media = media.ifEmpty { previous.media },
        saved = saved ?: previous.saved,
        due = due ?: previous.due,
        completed = completed ?: previous.completed,
        newest = newest || previous.newest,
        deadline = deadline || previous.deadline,
        minAmount = minAmount ?: previous.minAmount,
        maxAmount = maxAmount ?: previous.maxAmount,
        currency = if (minAmount != null || maxAmount != null) currency else previous.currency,
        tags = (previous.tags + tags).distinct(),
        minRuntime = minRuntime ?: previous.minRuntime,
        maxRuntime = maxRuntime ?: previous.maxRuntime,
        only = only.ifEmpty { previous.only },
        thisCollection = thisCollection || previous.thisCollection,
        collectionName = collectionName ?: previous.collectionName,
    )
}

/**
 * Reads a question with fixed rules: English, common Hindi and Bengali words, and a little romanised
 * Hindi. No model and no network. Whatever is not recognised is searched for as words, and every
 * recognised filter is shown so a wrong reading can be removed.
 */
object Interpreter {
    /** A word as typed, and folded for matching: lower case, no apostrophe or Devanagari dot. */
    private class Token(val typed: String, val folded: String) {
        var used = false
    }

    private class Words(text: String) {
        val tokens = SPLIT.split(text).filter { it.isNotEmpty() }.map { Token(it, fold(it)) }

        /** Where any of [phrases] starts among unused words, consuming it; -1 if none does. */
        fun take(vararg phrases: String): Int {
            for (phrase in phrases) {
                val parts = parts(phrase)
                for (start in 0..tokens.size - parts.size) {
                    if (parts.indices.all { !tokens[start + it].used && same(tokens[start + it].folded, parts[it]) }) {
                        parts.indices.forEach { tokens[start + it].used = true }
                        return start
                    }
                }
            }
            return -1
        }

        /** Passes over words from [index] that carry nothing, so they are not searched for either. */
        fun skip(index: Int, fillers: Set<String>): Int {
            var at = index
            while (tokens.getOrNull(at)?.folded in fillers) tokens[at++].used = true
            return at
        }

        /** Takes the word at [index] out of the question, unless there is none worth taking. */
        fun claim(index: Int): String? =
            tokens.getOrNull(index)?.takeIf { !it.used && it.folded !in STOPWORDS }?.also { it.used = true }?.typed

        fun startsWith(at: Int, phrases: Array<String>) = phrases.any { phrase ->
            val parts = parts(phrase)
            at + parts.size <= tokens.size && parts.indices.all { same(tokens[at + it].folded, parts[it]) }
        }

        fun has(vararg phrases: String) = phrases.any { phrase ->
            val parts = parts(phrase)
            (0..tokens.size - parts.size).any { start -> parts.indices.all { same(tokens[start + it].folded, parts[it]) } }
        }

        private fun same(word: String, wanted: String) =
            word == wanted || (wanted[0] >= '\u0900' && word.startsWith(wanted) && word.substring(wanted.length) in ENDINGS)
    }

    /** The folded words of each fixed phrase, worked out once: every question tries hundreds. */
    private val folded = java.util.concurrent.ConcurrentHashMap<String, List<String>>()

    private fun parts(phrase: String) = folded.getOrPut(phrase) { phrase.split(' ').map(::fold) }

    /** Normalised like the question, which splits letters such as য় in two. */
    private fun fold(word: String) = LocalAnalyzer.normalize(word).lowercase().replace("\u093C", "")

    private val SPLIT = Regex("[^\\p{L}\\p{M}\\p{N}#_-]+|(?<!\\p{L}|\\p{N})-|-(?!\\p{L}|\\p{N})")

    /** Compiled once: the Library reads every search through here. */
    private val patterns = java.util.concurrent.ConcurrentHashMap<String, Regex>()

    private fun rx(pattern: String) = patterns.getOrPut(pattern) { Regex(pattern) }

    /** Case and plural endings that may follow an Indic word. */
    private val ENDINGS = setOf("ে", "ের", "র", "টা", "টি", "গুলো", "গুলি", "গুলোর", "তে", "কে", "য়", "ें", "ों", "े", "ो", "एं", "याँ", "यों", "ं")
        .map { LocalAnalyzer.normalize(it).replace("\u093C", "") }.toSet()

    /** [keep] holds words searched for although they usually carry nothing. */
    fun interpret(question: String, today: LocalDate, previous: Request? = null, keep: Set<String> = emptySet()): Request {
        val (unquoted, quoted) = SearchQuery.unquote(LocalAnalyzer.normalize(question))
        // "today's" is "today"; "haven't" is "havent".
        var text = unquoted.replace(rx("(?i)['’]s\\b"), "").replace("'", "").replace("’", "")
            // "A/C" is one word, not "a" and "c".
            .replace(rx("(?i)\\b([a-z])/([a-z])\\b"), "$1$2")
        var request = Request()
        // "needs to be done" is an open task; "haven't yet finished" and "never watched" are plain negatives.
        val toDo = TO_BE_DONE.containsMatchIn(text) || TO_DO_WHEN.containsMatchIn(text)
        text = text.replace(TO_BE_DONE, "not done").replace(TO_DO_WHEN, "").replace(NEGATION, "not ")

        // Running times, only where films or series are being asked about: recipes and journeys have times too.
        if (WATCHABLE.containsMatchIn(text)) {
            for (match in RUNTIME.findAll(text).toList().reversed()) {
                val number = match.groups["n"]?.value ?: match.groups["m"]!!.value
                val amount = number.toDoubleOrNull() ?: NUMBER_WORDS[number.lowercase()] ?: continue
                val half = if (match.groups["half"] != null) 0.5 else 0.0
                val hours = (match.groups["u"] ?: match.groups["v"])!!.value.let { !it.lowercase().startsWith("m") && !it.startsWith("मिनट") && !it.startsWith("মিনিট") }
                val minutes = ((amount + half) * if (hours) 60 else 1).toInt()
                val more = match.groups["way"]?.value?.lowercase() in MORE_THAN
                request = if (more) request.copy(minRuntime = minutes) else request.copy(maxRuntime = minutes)
                text = text.removeRange(match.range)
            }
        }

        // "between 500 and 1000". Two years, with no currency, are not amounts.
        rx("(?i)\\bbetween\\s+$MONEY\\s+(?:and|to|-)\\s+$SECOND_MONEY(?!\\s*[ap]\\.?m\\b)").find(text)?.let { match ->
            val low = match.groups["n"]!!.value.toBigDecimalOrNull() ?: return@let
            val high = match.groups["m"]!!.value.toBigDecimalOrNull() ?: return@let
            val lowScale = match.groups["s"]?.value
            val highScale = match.groups["t"]?.value
            val years = listOf(low, high).all { it >= BigDecimal(1900) && it <= BigDecimal(2100) }
            if (low > high && lowScale == highScale || years && match.value.none { it in "₹$€£" }) return@let
            fun minor(number: BigDecimal, scale: String?) =
                number.multiply(BigDecimal.valueOf(LocalAnalyzer.multiplier(scale, number))).movePointRight(2).toLong()
            // "between 1 and 2 lakh" is lakhs at both ends.
            request = request.copy(
                minAmount = minor(low, lowScale ?: highScale), maxAmount = minor(high, highScale), currency = currency(match.value),
            )
            text = text.removeRange(match.range)
        }

        // Amounts first: their digits must not become search words.
        fun amount(pattern: Regex, max: Boolean) {
            val match = pattern.find(text) ?: return
            val number = match.groups["n"]!!.value.toBigDecimalOrNull() ?: return
            val times = LocalAnalyzer.multiplier(match.groups["s"]?.value, number)
            val minor = number.multiply(BigDecimal.valueOf(times)).movePointRight(2).toLong()
            val unit = currency(match.value)
            request = if (max) request.copy(maxAmount = minor, currency = unit) else request.copy(minAmount = minor, currency = unit)
            text = text.removeRange(match.range)
        }
        amount(rx("(?i)\\b(?:under|below|less than|up ?to|at most|cheaper than)\\s+$MONEY"), true)
        amount(rx("(?i)\\b(?:over|above|more than|at least|costlier than)\\s+$MONEY"), false)
        amount(rx("$MONEY\\s*(?:से कम|तक|এর কম|টাকার কম|র কম|এর নিচে)"), true)
        amount(rx("$MONEY\\s*(?:से ज़?्यादा|से ज्यादा|से अधिक|র বেশি|এর বেশি|টাকার বেশি)"), false)

        val words = Words(text)
        fun take(vararg phrases: String) = words.take(*phrases) >= 0

        // ---- Left out: "without X", "with no X", "बिना X", and "X के बिना" or "X ছাড়া". Never searched for.
        val without = mutableListOf<String>()
        /** Leaves out what is named from [start]: "a or b", "green chilli". */
        fun leaveOut(start: Int) {
            var at = words.skip(start, EXCLUSION_FILLERS)
            while (true) {
                // "green chilli" or "baking powder" is one thing, and none of its words may be required. Only a
                // known first half takes the next word, or "without egg yesterday" would stop leaving out egg.
                val parts = mutableListOf(words.claim(at) ?: break)
                while (parts.size < 3 && words.tokens.getOrNull(at + 1)?.folded.let { next ->
                        next !in NEVER_JOINED && (fold(parts.last()) in MODIFIERS || next in SECOND_HALVES)
                    }
                ) {
                    parts += words.claim(at + 1)?.also { at++ } ?: break
                }
                without += parts.joinToString(" ")
                if (words.tokens.getOrNull(at + 1)?.folded !in setOf("or", "and", "nor")) break
                at = words.skip(at + 2, EXCLUSION_FILLERS)
            }
        }
        while (true) {
            val at = words.take("ছাড়া", "ছাড়াই", "के बिना", "के बगैर")
            if (at < 0) break
            words.claim(at - 1)?.let(without::add)
        }
        for (phrase in listOf("without", "with no", "बिना", "बगैर", "bina", "except")) {
            while (true) {
                val at = words.take(phrase).takeIf { it >= 0 } ?: break
                leaveOut(at + phrase.split(' ').size)
            }
        }

        val follow = previous != null && words.has(*FOLLOW_UPS)
        // Whether the question opens by pointing back, as in "show me only the tax one".
        val pointsBack = words.tokens.indices.takeWhile { it == 0 || words.tokens[it - 1].folded in LEAD_INS }
            .any { words.startsWith(it, FOLLOW_UPS) }

        request = request.copy(
            intent = when {
                take("summarize", "summarise", "summary", "summarization", "सारांश", "সারাংশ", "সারসংক্ষেপ") -> Intent.SUMMARIZE
                take("how many", "count", "number of", "कितने", "कितनी", "কয়টি", "কতগুলো", "কতটি", "কটা") -> Intent.COUNT
                take("random", "surprise me", "pick one", "pick a", "pick something", "choose one", "कोई एक", "যেকোনো একটা", "যেকোনো") -> Intent.RANDOM
                else -> Intent.FIND
            },
        )

        if (take("this collection", "इस संग्रह", "इस कलेक्शन", "এই সংগ্রহ", "এই কালেকশন")) {
            request = request.copy(thisCollection = true)
        } else {
            rx("(?i)\\bin (?:the |my )?collection (?:called |named )?([\\p{L}\\p{M}\\p{N}_-]+)").find(text)?.let { match ->
                request = request.copy(collectionName = match.groupValues[1])
                take(fold(match.value.trim()))
            } ?: rx("(?i)\\b(?:in )?(?:the |my )([\\p{L}\\p{M}\\p{N}_-]+) collection\\b").find(text)
                // "my stamp collection" is ordinary words unless a summary or "in" says a collection is meant.
                ?.takeIf { request.intent == Intent.SUMMARIZE || it.value.startsWith("in ", ignoreCase = true) }?.let { match ->
                request = request.copy(collectionName = match.groupValues[1])
                take(fold(match.value.trim()))
            }
        }

        // ---- Finished or not. Negatives first, or "not watched" would read as "watched".
        val watch = setOf(EntryType.MOVIE, EntryType.SERIES)
        val read = setOf(EntryType.BOOK, EntryType.ARTICLE)
        fun progress(value: Progress, media: Set<EntryType>, vararg phrases: String) {
            if (request.progress == null && take(*phrases)) request = request.copy(progress = value, media = media)
        }
        progress(
            Progress.NOT_DONE, watch, "have not watched", "havent watched", "not yet watched", "not watched", "didnt watch", "unwatched",
            "not seen", "havent seen", "not finished watching", "नहीं देखी", "नहीं देखा", "नहीं देखे", "दেখিনি", "দেখিনি", "দেখা হয়নি", "না দেখা",
        )
        progress(
            Progress.NOT_DONE, read, "have not read", "havent read", "not yet read", "not read", "unread", "not finished reading", "नहीं पढ़ी", "नहीं पढ़ा",
            "পড়িনি", "পড়া হয়নি", "না পড়া",
        )
        progress(Progress.WANT, setOf(EntryType.PLACE), "want to visit", "want to go", "to visit", "घूमने जाना है", "যেতে চাই")
        progress(Progress.WANT, setOf(EntryType.RECIPE), "want to cook", "to cook later", "बनाना चाहता", "বানাতে চাই")
        progress(Progress.WANT, setOf(EntryType.PRODUCT), "want to buy", "खरीदना चाहता", "কিনতে চাই")
        progress(Progress.WANT, setOf(EntryType.MUSIC), "want to listen", "सुनना है", "শুনতে চাই")
        progress(Progress.NOT_DONE, emptySet(), "not finished", "not completed", "not done", "didnt finish", "didnt complete", "पूरा नहीं", "শেষ হয়নি")
        progress(Progress.WANT, watch, "want to watch", "to watch", "watchlist", "watch list", "देखनी है", "দেখতে চাই")
        progress(Progress.WANT, read, "want to read", "to read", "reading list", "पढ़नी है", "পড়তে চাই")
        progress(Progress.ACTIVE, read, "unfinished reading", "continue reading")
        progress(Progress.ACTIVE, emptySet(), "unfinished", "in progress", "half finished", "अधूरा", "अधूरी", "অসমাপ্ত")
        // "Finance reading" is something to read; "reading" alone means started only when someone is doing it.
        val doing = words.has("am", "im", "i", "currently", "still", "book", "books", "article", "articles", "series", "show", "shows", "film", "films", "movie", "movies") ||
            words.tokens.size == 1
        progress(Progress.ACTIVE, watch, "currently watching")
        progress(Progress.ACTIVE, read, "currently reading")
        if (doing) {
            progress(Progress.ACTIVE, watch, "watching")
            progress(Progress.ACTIVE, read, "reading")
        }
        progress(Progress.DONE, watch, "already watched", "have watched", "watched", "देख ली", "देख लिया", "দেখেছি", "দেখা হয়েছে")
        progress(Progress.DONE, read, "already read", "have read", "finished reading", "पढ़ ली", "पढ़ लिया", "পড়েছি", "পড়া হয়েছে")
        progress(Progress.DONE, emptySet(), "finished", "completed", "done", "पूरे हुए", "पूरा हुआ", "শেষ হয়েছে")

        // ---- Dates
        val dueWords = arrayOf("due", "deadline", "deadlines", "pay by", "expiring", "expires", "देय", "अंतिम तिथि", "শেষ তারিখ", "বাকি")
        val savedWords = arrayOf(
            "saved", "save", "added", "captured", "kept", "सेव", "सहेजा", "सहेजे", "सहेजी", "रखा", "रखे", "সেভ", "সংরক্ষণ", "সংরক্ষিত", "রেখেছি",
            "রেখেছিলাম",
        )
        val anyDue = words.has(*dueWords)
        val anySaved = words.has(*savedWords)
        val past = anySaved || words.has("था", "थी", "थे", "किया था", "ছিল", "করেছিলাম")
        val now = today.toEpochDay()
        val monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        val first = today.withDayOfMonth(1)
        var due: Days? = null
        var saved: Days? = null
        var completed: Days? = null

        fun isTask() = words.has("task", "tasks", "todo", "todos", "काम", "कार्य", "কাজ", "টাস্ক")

        /** Puts a date phrase found at [start] on the due date or the saved date. */
        fun place(start: Int, days: Days) {
            fun near(list: Array<String>) = (maxOf(0, start - 2) until start).any { i -> list.any { fold(it) == words.tokens[i].folded } }
            val forDue = when {
                near(dueWords) -> true
                near(savedWords) -> false
                days.from != null && days.from > now -> true
                else -> (isTask() || anyDue || toDo) && !anySaved
            }
            val finished = request.progress == Progress.DONE && isTask() && !near(dueWords) && !near(savedWords) &&
                (days.from == null || days.from <= now)
            // "since Monday", "before Friday", "not last week", "not from last month".
            fun word(back: Int) = words.tokens.getOrNull(start - back)?.takeIf { !it.used }
            val lead = word(1)
            val negation = lead?.takeIf { it.folded in NEGATIONS }
                ?: word(2)?.takeIf { it.folded in NEGATIONS && lead?.folded in setOf("from", "in", "due", "saved", "added") }
            val range = when {
                lead?.folded == "since" -> Days(days.from, now, "since ${days.words}")
                lead?.folded == "before" && days.from != null ->
                    // Something still to come is due up to that day; something saved was saved before it.
                    if (forDue && days.from > now) Days(now, days.to, "before ${days.words}") else Days(null, days.from - 1, "before ${days.words}")
                negation != null -> days.copy(outside = true)
                else -> days
            }
            if (range !== days) {
                lead?.used = true
                negation?.used = true
            }
            when {
                finished -> completed = range
                forDue -> due = range
                else -> saved = range
            }
        }

        fun date(days: Days, vararg phrases: String) {
            val start = words.take(*phrases)
            if (start >= 0) place(start, days)
        }

        fun span(from: LocalDate, to: LocalDate, label: String) = Days(from.toEpochDay(), to.toEpochDay(), label)
        fun day(offset: Long, label: String) = Days(now + offset, now + offset, label)

        date(day(2, "the day after tomorrow"), "day after tomorrow", "परसों", "পরশু")
        date(day(1, "tomorrow"), "tomorrow", "tmrw", "आने वाले कल", "আগামীকাল", "আগামী কাল")
        date(day(-2, "the day before yesterday"), "day before yesterday")
        date(day(-1, "yesterday"), "yesterday", "बीते कल", "গতকাল", "গত কাল")
        // "kal" and কাল mean both: the past if the question is about something already done.
        date(if (past) day(-1, "yesterday") else day(1, "tomorrow"), "कल", "কাল", "kal")
        date(day(0, "today"), "today", "tonight", "आज", "আজ", "aaj")
        date(
            span(monday.minusWeeks(1), monday.minusDays(1), "last week"),
            "last week", "previous week", "पिछले हफ्ते", "पिछले सप्ताह", "पिछले हफ़्ते", "গত সপ্তাহ", "গত সপ্তাহে", "pichle hafte", "pichhle hafte",
        )
        val saturday = monday.plusDays(5)
        date(span(saturday, saturday.plusDays(1), "this weekend"), "this weekend")
        date(span(saturday.plusWeeks(1), saturday.plusWeeks(1).plusDays(1), "next weekend"), "next weekend")
        date(span(saturday.minusWeeks(1), saturday.minusWeeks(1).plusDays(1), "last weekend"), "last weekend")
        date(span(monday, monday.plusDays(6), "this week"), "this week", "इस हफ्ते", "इस सप्ताह", "इस हफ़्ते", "এই সপ্তাহ", "এই সপ্তাহে")
        date(span(monday.plusWeeks(1), monday.plusDays(13), "next week"), "next week", "अगले हफ्ते", "अगले सप्ताह", "পরের সপ্তাহ", "আগামী সপ্তাহ")
        date(
            span(first.minusMonths(1), first.minusDays(1), "last month"),
            "last month", "previous month", "पिछले महीने", "গত মাস", "গত মাসে", "pichle mahine",
        )
        date(span(first, first.plusMonths(1).minusDays(1), "this month"), "this month", "इस महीने", "এই মাস", "এই মাসে")
        date(span(first.plusMonths(1), first.plusMonths(2).minusDays(1), "next month"), "next month", "अगले महीने", "পরের মাস", "আগামী মাস")
        date(span(today.withDayOfYear(1).minusYears(1), today.withDayOfYear(1).minusDays(1), "last year"), "last year", "पिछले साल", "গত বছর")
        date(span(today.withDayOfYear(1), today.withDayOfYear(1).plusYears(1).minusDays(1), "this year"), "this year", "इस साल", "এই বছর")
        date(span(today.minusDays(14), today, "recently"), "recently", "हाल ही", "হালে", "সম্প্রতি")

        fun count(word: String) = word.toLongOrNull() ?: 1
        fun move(from: LocalDate, by: Long, unit: String) = when (unit.lowercase()) {
            "day" -> from.plusDays(by)
            "week" -> from.plusWeeks(by)
            "month" -> from.plusMonths(by)
            else -> from.plusYears(by)
        }
        // "last 10 days", "next 3 weeks"
        rx("(?i)\\b(last|past|next|coming)\\s+(\\d{1,3})\\s+(day|week|month)s?\\b").find(text)?.let { match ->
            val (way, count, unit) = match.destructured
            val n = count.toLong()
            val ahead = way.lowercase() == "next" || way.lowercase() == "coming"
            val days = if (ahead) span(today, move(today, n, unit), match.value) else span(move(today, -n, unit), today, match.value)
            val start = words.take(match.value)
            if (start >= 0) place(start, days)
        }
        // "2 days ago" is that day, "a week ago" that calendar week; "more than" reaches back from there.
        rx("(?i)\\b(?:(more than|over|older than) )?(\\d{1,3}|a|an|one) (day|week|month|year)s? ago\\b").find(text)?.let { match ->
            val (more, number, unit) = match.destructured
            val then = move(today, -count(number), unit)
            val days = when {
                more.isNotEmpty() -> Days(null, then.toEpochDay(), match.value)
                unit.lowercase() == "week" -> then.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                    .let { span(it, it.plusDays(6), match.value) }
                unit.lowercase() == "month" -> span(then.withDayOfMonth(1), then.with(TemporalAdjusters.lastDayOfMonth()), match.value)
                unit.lowercase() == "year" -> span(then.withDayOfYear(1), then.with(TemporalAdjusters.lastDayOfYear()), match.value)
                else -> span(then, then, match.value)
            }
            val start = words.take(match.value)
            if (start >= 0) place(start, days)
        }
        // "in 3 days" is that day; "within 3 days" is any day until then, or back from today for something saved.
        // Only where a date is being asked about: "learn Spanish in 30 days" is a title.
        val savedOnly = anySaved && !anyDue
        val scheduled = anyDue || toDo || isTask() || words.has(
            "coming up", "bill", "bills", "payment", "payments", "reminder", "reminders", "event", "events", "appointment", "appointments",
        )
        rx("(?i)\\b(in|within) (\\d{1,3}|a|an|one) (day|week|month)s?\\b").find(text)?.let { match ->
            val (way, number, unit) = match.destructured
            val within = way.lowercase() == "within"
            if (!scheduled && !(within && savedOnly)) return@let
            val days = if (within && savedOnly) {
                span(move(today, -count(number), unit), today, match.value)
            } else {
                val then = move(today, count(number), unit)
                span(if (within) today else then, then, match.value)
            }
            val start = words.take(match.value)
            if (start >= 0) place(start, days)
        }
        // "in March", "in March 2026": the latest one begun, or the next one for something due.
        rx("(?i)\\b(?:(?:in|during|from) |(?<=\\bsince |\\bbefore ))(january|february|march|april|may|june|july|august|september|october|november|december)(?: (\\d{4}))?\\b")
            .find(text)?.let { match ->
                val month = MONTHS.indexOf(match.groupValues[1].lowercase()) + 1
                var start = LocalDate.of(match.groupValues[2].toIntOrNull() ?: today.year, month, 1)
                if (match.groupValues[2].isEmpty()) {
                    if (anyDue && start.plusMonths(1) <= today) start = start.plusYears(1)
                    if (!anyDue && start > today) start = start.minusYears(1)
                }
                val at = words.take(match.value)
                if (at >= 0) place(at, span(start, start.plusMonths(1).minusDays(1), match.value))
            }

        // A weekday is the coming one, or the latest one for something already saved or "last Friday".
        rx("(?i)\\b(?:(next|last|this|on) )?(monday|tuesday|wednesday|thursday|friday|saturday|sunday)\\b").find(text)?.let { match ->
            val weekday = DayOfWeek.valueOf(match.groupValues[2].uppercase())
            val since = text.substring(0, match.range.first).trimEnd().endsWith("since", ignoreCase = true)
            val back = since || match.groupValues[1].lowercase() == "last" || (anySaved && !anyDue)
            val date = today.with(if (back) TemporalAdjusters.previous(weekday) else TemporalAdjusters.nextOrSame(weekday))
            val at = words.take(match.value)
            if (at >= 0) place(at, span(date, date, match.value))
        }

        if (take("overdue", "past due", "बकाया", "মেয়াদোত্তীর্ণ")) {
            due = Days(null, now - 1, "before today")
        }
        request = request.copy(saved = saved, due = due, completed = completed)
        val mentionsDeadline = take("deadline", "deadlines", "अंतिम तिथि", "শেষ তারিখ", "समय सीमा", "সময়সীমা")
        val mentionsDue = take("due", "देय", "বাকি", "pay by")
        // "deadlines" alone asks for anything dated; with a range the range already says so.
        if (due == null && (mentionsDeadline || mentionsDue)) request = request.copy(deadline = true)

        // ---- What kind of thing
        val kinds = mutableSetOf<Kind>()
        fun kind(vararg phrases: String, of: () -> Unit) {
            var found = false
            while (take(*phrases)) found = true
            if (found) of()
        }
        kind("task", "tasks", "todo", "todos", "to-do", "to-dos", "काम", "कामों", "कार्य", "কাজ", "টাস্ক") { kinds += Kind.TASK }
        kind("screenshot", "screenshots", "screen shot", "screen shots", "स्क्रीनशॉट", "স্ক্রিনশট") { kinds += Kind.IMAGE }
        kind("photo", "photos", "picture", "pictures", "image", "images", "फोटो", "तस्वीर", "তস্বীর", "ছবি") { kinds += Kind.IMAGE }
        kind("voice note", "voice notes", "audio", "recording", "recordings", "रिकॉर्डिंग", "রেকর্ডিং") { kinds += Kind.AUDIO }
        kind("note", "notes", "नोट", "नोट्स", "নোট", "নোটস") { kinds += listOf(Kind.NOTE, Kind.TEXT) }
        kind("video", "videos", "वीडियो", "ভিডিও") { kinds += Kind.VIDEO }
        kind("pdf", "pdfs") { kinds += Kind.PDF }
        kind("link", "links", "website", "websites", "webpage", "webpages", "लिंक", "লিঙ্ক") { kinds += Kind.URL }
        kind("document", "documents", "docs", "file", "files", "दस्तावेज", "दस्तावेज़", "নথি", "ডকুমেন্ট") {
            // "summarize the documents in this collection" means everything in it.
            if (request.intent != Intent.SUMMARIZE) kinds += listOf(Kind.PDF, Kind.FILE)
        }

        var entry: EntryType? = null
        fun type(value: EntryType, vararg phrases: String) {
            if (entry == null && take(*phrases)) entry = value
        }
        type(EntryType.RECIPE, "recipe", "recipes", "रेसिपी", "व्यंजन", "রেসিপি")
        type(EntryType.MOVIE, "film", "films", "movie", "movies", "फिल्म", "फ़िल्म", "मूवी", "সিনেমা", "মুভি", "চলচ্চিত্র")
        type(EntryType.SERIES, "tv show", "tv shows", "web series", "series", "सीरीज", "সিরিজ")
        type(EntryType.BOOK, "book", "books", "किताब", "किताबें", "বই")
        type(EntryType.ARTICLE, "article", "articles", "लेख", "প্রবন্ধ", "আর্টিকেল")
        type(EntryType.PRODUCT, "product", "products", "wishlist")
        type(EntryType.PLACE, "places", "जगहें", "জায়গা")
        type(EntryType.EVENT, "event", "events")
        type(EntryType.STUDY, "study material", "study materials")
        type(EntryType.BILL, "bills", "बिल", "বিল")
        type(EntryType.MUSIC, "songs", "गाना", "गाने", "संगीत", "গান", "সঙ্গীত")
        type(EntryType.GUIDE, "guides", "गाइड", "মার্গদর্শিকা", "গাইড")

        val newest = take("latest", "newest", "most recent")
        val tags = words.tokens.filter { !it.used && it.typed.startsWith("#") && it.typed.length > 1 }
            .onEach { it.used = true }.flatMap { Tags.list(Tags.store(listOf(it.typed))) }

        // "no egg" and "not horror", only where they cannot be a number or a complaint ("not working").
        val named = entry != null || kinds.isNotEmpty()
        words.tokens.forEachIndexed { i, token ->
            if (token.used || token.folded != "no" && token.folded != "not") return@forEachIndexed
            val target = words.tokens.getOrNull(i + 1)?.takeIf { !it.used && it.folded !in STOPWORDS && it.folded.none(Char::isDigit) }
                ?: return@forEachIndexed
            val alone = words.tokens.none { !it.used && it !== target && it.folded !in STOPWORDS }
            val excludes = target.folded !in NEVER_EXCLUDED && if (token.folded == "no") {
                named
            } else {
                (named || alone) && !target.folded.endsWith("ing") && !target.folded.endsWith("ed")
            }
            if (excludes) {
                token.used = true
                leaveOut(i + 1)
            }
        }

        words.tokens.filter { !it.used && it.folded in STOPWORDS && it.folded !in keep }.forEach { it.used = true }
        val terms = (
            words.tokens.filter { !it.used }.flatMap { it.typed.split('-', '_', '#') }
                .filter { it.isNotEmpty() && (fold(it) !in STOPWORDS || fold(it) in keep) } + quoted
            ).distinct()

        if (toDo && kinds.isEmpty() && entry == null) kinds += Kind.TASK

        request = request.copy(
            terms = terms, quoted = quoted.toSet(), without = without.distinct(), newest = newest, kinds = kinds, entryType = entry, tags = tags,
            // A question with words of its own is a new one unless it opens by pointing back.
            followUp = follow && (terms.isEmpty() || pointsBack),
            // A named type makes "unwatched" unambiguous.
            media = if (entry != null) emptySet() else request.media,
        )
        if (!request.followUp) return request
        val narrowed = request.narrowing(previous!!)
        return if (request.intent == Intent.FIND && previous.intent == Intent.SUMMARIZE) narrowed.copy(intent = Intent.SUMMARIZE) else narrowed
    }

    private val FOLLOW_UPS = arrayOf(
        "those", "these", "them", "of these", "the ones", "only", "just the", "उनमें", "इनमें", "उनमे", "इनमे", "सिर्फ", "केवल", "শুধু", "ওগুলোর", "এগুলোর",
        "ওগুলো", "এগুলো",
    )

    /** What may come before the word that points back. */
    private val LEAD_INS = (
        "show me and now but also then so can you please just which what of about from in out list give see the मुझे अब और এখন আর"
        ).split(' ').toSet()

    private val NEGATIONS = setOf("not", "except")

    /** Said after "not" about the thing asked for, not to leave it out. */
    private val NEVER_EXCLUDED = setOf("paid", "sent", "done", "sure", "well", "good", "yet", "here", "there", "able", "found", "come", "objection", "claim", "cost", "entry")

    private fun currency(text: String): String {
        val unit = text.lowercase()
        return when {
            "$" in unit || "usd" in unit || "dollar" in unit -> "USD"
            "€" in unit || "eur" in unit -> "EUR"
            "£" in unit || "gbp" in unit || "pound" in unit -> "GBP"
            else -> "INR"
        }
    }

    /** A number followed by one of these counts something other than money. */
    private const val MEASURES = "min(?:ute)?s?|h(?:ou)?rs?|sec(?:ond)?s?|days?|weeks?|months?|years?|g|gms?|grams?|kg|ml|" +
        "litres?|liters?|cal(?:orie)?s?|kcal|pages?|km|people|persons?|servings?"

    private val MONEY = "(?:₹|rs\\.?\\s?|inr\\s?|\\$|usd\\s?|€|£)?\\s?(?<n>\\d+(?:\\.\\d{1,2})?)" +
        "(?!\\d|\\.\\d|\\s?%|\\s?(?:$MEASURES)(?![\\p{L}\\p{M}]))" +
        "(?:(?<s>\\s?(?:${LocalAnalyzer.SCALE_WORDS})|l)(?![\\p{L}\\p{M}]))?" +
        "(?:\\s?(?:rupees|rs|inr|usd|dollars|eur|pounds|रुपये|रुपए|টাকা))?"

    /** [MONEY] again, under group names of its own. */
    private val SECOND_MONEY = MONEY.replace("(?<n>", "(?<m>").replace("(?<s>", "(?<t>")

    private val TO_DO_WHEN = Regex(
        "(?i)\\b(?:(?:what )?(?:do|did) i (?:have|need) to do|have i got to do|(?:what )?should i do|to do)\\b(?= (?:today|tonight|tomorrow|this week|this weekend))",
    )
    private val WATCHABLE = Regex("(?i)\\b(?:films?|movies?|series|shows?|watch|watchlist)\\b|फिल्म|फ़िल्म|मूवी|सीरीज|সিনেমা|মুভি|সিরিজ")
    private val RUNTIME = Regex(
        "(?i)(?:\\b(?<way>under|below|less than|shorter than|at most|up ?to|within|over|above|more than|longer than|at least)\\s+" +
            "(?<n>\\d+(?:\\.\\d+)?|an?|one|two|three|four|five|six)(?<half> and a half)?\\s*(?<u>hours?|hrs?|minutes?|mins?)\\b)" +
            "|(?<![\\p{L}\\p{M}\\p{N}])(?<m>\\d+(?:\\.\\d+)?|एक|दो|तीन|এক|দুই|তিন)\\s*(?<v>घंटे|घंटा|मिनट|ঘণ্টার|ঘন্টার|মিনিটের)\\s*(?:से कम|तक|এর কম|কম)",
    )
    private val MORE_THAN = setOf("over", "above", "more than", "longer than", "at least")
    private val NUMBER_WORDS = mapOf(
        "a" to 1.0, "an" to 1.0, "one" to 1.0, "two" to 2.0, "three" to 3.0, "four" to 4.0, "five" to 5.0, "six" to 6.0,
        "एक" to 1.0, "दो" to 2.0, "तीन" to 3.0, "এক" to 1.0, "দুই" to 2.0, "তিন" to 3.0,
    )

    private val TO_BE_DONE = Regex(
        "(?i)\\b(?:(?:that |which )?(?:still )?(?:needs?|remains?|is|are|has|have|left)(?: yet)? |still |yet )?" +
            "to be (?:done|finished|completed)\\b",
    )
    private val NEGATION = Regex(
        "(?i)\\b(?:never|not|havent|hasnt|hadnt|have not|has not|had not)(?: yet| been)* (?=(?:watched|seen|read|finished|completed|done)\\b)",
    )

    private val MONTHS = listOf(
        "january", "february", "march", "april", "may", "june", "july", "august", "september", "october", "november", "december",
    )

    private val EXCLUSION_FILLERS = setOf("a", "an", "any", "the", "added", "extra", "using")

    /** First halves of two-word ingredients and the like. */
    private val MODIFIERS = (
        "green red black white yellow olive baking soy soya fish oyster garam bay heavy sour spring sweet brown caster icing " +
            "whole ground dried fresh vegetable sunflower sesame coconut peanut condensed evaporated हरी लाल काली কাঁচা শুকনো"
        ).split(' ').map(::fold).toSet()

    private val SECOND_HALVES = (
        "cheese yolk white whites powder stock syrup flour sauce paste milk oil seed seeds butter cream मिर्च"
        ).split(' ').map(::fold).toSet()

    /** What is being looked for, or when: never part of what is left out. */
    private val NEVER_JOINED = (
        "recipe recipes dish dishes note notes link links film films movie movies book books " +
            "today yesterday tomorrow tonight last this next week weekend month year"
        ).split(' ').toSet()

    internal val STOPWORDS = (
        "a an the i im me my mine you your we our it its this that these those them they their of in on at to for from with without by " +
            "and or but not no is are am was were be been being do does did done have has had having can could will would should shall " +
            "may might must what whats which who whom whose when where why how find show search look get give list see tell display open " +
            "fetch pull bring all any some every each please kindly about regarding related containing contain contains mentioning mentions " +
            "mention said say says save saved saving added add captured kept keep stored store there here just only also still yet ever " +
            "now then than so if as into over under items item things thing stuff something anything everything one ones library " +
            "recent latest newest under below ive " +
            "मेरे मेरा मेरी मैं मैंने मुझे मुझको को का की के में से पर और या है हैं था थी थे हो हुआ हुए हुई किया किए की गई गया जो कि वह वे यह ये इस उस " +
            "इन उन एक कुछ कोई सब सभी कौन क्या कब कहाँ कहां कैसे दिखाओ दिखाएं दिखाइए खोजो खोजें खोज ढूंढो निकालो बताओ बारे वाली वाला वाले " +
            "सेव सहेजा सहेजे सहेजी रखा रखे साथ लिए तक भी ही सिर्फ केवल उनमें इनमें उनमे इनमे करो कर दो हमने " +
            "আমার আমি আমাকে আমাদের এর ও এবং বা কি কী কোন কোনটা কোনগুলো যা যে সেই এই ওই সব কিছু একটা একটি দেখাও দেখান খুঁজে খুঁজুন বের করো " +
            "করুন করেছি করেছিলাম সেভ সংরক্ষণ রেখেছি রেখেছিলাম রাখা সম্পর্কে নিয়ে জন্য থেকে মধ্যে আছে ছিল শুধু দিয়ে যুক্ত ওয়ালা " +
            "ওগুলোর এগুলোর ওগুলো এগুলো " +
            "mera meri mere mujhe maine ko ka ki ke mein se aur hai hain tha thi dikhao dikha khojo batao wali wala wale bare baare ne ने"
        ).split(' ').map { LocalAnalyzer.normalize(it).lowercase().replace("\u093C", "") }.toSet()
}
