package com.ailamp.app

/** Converts reply text to speech without changing the displayed Markdown. */
internal object SpeechText {
    private val link = Regex("""!?\[([^\]]*)\]\([^)]+\)""")
    private val rules = Regex(
        """^[ \t]*(?:`{3,}[^\n]*|~{3,}[^\n]*|(?:\*\s*){3,}|(?:-\s*){3,}|(?:_\s*){3,})$""",
        RegexOption.MULTILINE,
    )
    private val linePrefix = Regex(
        """^[ \t]*(?:>+[ \t]*|#{1,6}[ \t]+|[-+*][ \t]+|\d+[.)][ \t]+)(?:\[[ xX]\][ \t]+)?""",
        RegexOption.MULTILINE,
    )
    private val pairedTilde = Regex("""(?<!\w)~([^\s~][^~]*?)~(?!\w)""")
    // Streaming chat can deliver the opening and closing marks in different utterances.
    private val delimiters = Regex("""`+|~~+|(?<!\w)[*_]{2,}|[*_]{2,}(?!\w)""")
    private val singleEmphasis = Regex("""(?<!\w)[*_](?=[\p{L}\p{N}])|(?<=[\p{L}\p{N}])[*_](?!\w)""")
    private val isolatedMarkers = Regex("""^[ \t]*[*_~]+(?=[ \t]|$)|(?<!\S)[*_~]+[ \t]*$""", RegexOption.MULTILINE)
    private val symbols = Regex("""\p{So}|[\uFE00-\uFE0F\u200D]""")

    private val visualArrows = Regex(
        """[←-⇿⟰-⟿⤀-⥿]|<?[-=]{1,3}>|<[-=]{1,3}|[<>]""",
    )
    private val decorativeStars = Regex("""[*∗⋆★☆✦✧]""")
    private val word = Regex("""[\p{L}\p{N}]+""")
    private val openingPunctuation = Regex("""^[\s«»„“”"'\[\]():;,!?….—–-]+""")

    fun withoutRepeatedIntroduction(text: String, introduction: String): String {
        val speech = clean(text)
        val expected = word.findAll(clean(introduction)).map { it.value }.toList()
        if (expected.isEmpty()) return speech

        val actual = word.findAll(speech).take(expected.size).toList()
        if (actual.size != expected.size || actual.zip(expected).any { (match, token) ->
                !match.value.equals(token, ignoreCase = true)
            }
        ) return speech

        return speech.substring(actual.last().range.last + 1).replaceFirst(openingPunctuation, "")
    }

    fun clean(text: String): String = text
        .replace(link, "$1")
        .replace(rules, "")
        .replace(linePrefix, "")
        .replace(delimiters, "")
        .replace(pairedTilde, "$1")
        .replace(singleEmphasis, "")
        .replace(isolatedMarkers, "")
        .replace(visualArrows, " ")
        .replace(decorativeStars, "")
        .replace(symbols, "")
        .trim()
}
