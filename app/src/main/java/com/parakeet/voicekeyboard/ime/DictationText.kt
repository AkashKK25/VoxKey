package com.parakeet.voicekeyboard.ime

/**
 * Decides how dictated text is joined to what is already in the text field.
 * Pure logic, no Android dependencies.
 */
object DictationText {

    /**
     * @param before up to a few characters in front of the cursor ("" at the start of the field).
     * @param raw what the model produced.
     */
    fun prepare(before: String, raw: String): String {
        val capitalize = shouldCapitalize(before)
        val text = if (capitalize) {
            raw.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
        } else {
            raw
        }
        return if (needsLeadingSpace(before)) " $text" else text
    }

    internal fun shouldCapitalize(before: String): Boolean {
        if (before.isEmpty()) return true
        val lastNonSpace = before.trimEnd(' ', '\t').lastOrNull() ?: return false
        return lastNonSpace == '.' || lastNonSpace == '!' || lastNonSpace == '?' || lastNonSpace == '\n'
    }

    internal fun needsLeadingSpace(before: String): Boolean {
        val last = before.lastOrNull() ?: return false
        if (last.isWhitespace()) return false
        // Nothing to separate from: an opening bracket or quote, a slash, a dash in a compound.
        if (last in OPENERS) return false
        val prev = before.getOrNull(before.length - 2)
        if (last == '"' || last == '\'' || last == '-') {
            // Quote or hyphen that starts a word (after a space, an opening bracket or the start)
            // belongs to what follows for quotes ("hello) and to a list or dash for hyphens.
            val atWordStart = prev == null || prev.isWhitespace() || prev in OPENERS
            return if (last == '-') atWordStart else !atWordStart
        }
        return true
    }

    private const val OPENERS = "([{<“‘/–—"
}
