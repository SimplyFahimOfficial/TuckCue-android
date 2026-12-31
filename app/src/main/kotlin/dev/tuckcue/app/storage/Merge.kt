package dev.tuckcue.app.storage

/** Three-way merge of one text field. */
object Merge {
    /** The text to keep, or null when both sides changed [base] differently and the owner must choose. */
    fun field(base: String, mine: String, theirs: String): String? = when {
        mine == base -> theirs
        theirs == base || theirs == mine -> mine
        else -> null
    }
}
