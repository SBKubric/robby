package com.sbkubric.robby.core.bridge

/**
 * Which numbers the reverse bridge may dial with the server phone's SIM, and the one way a number is written.
 *
 * A number is checked in this order: its grammar (and ten national digits after `+7`), then [denyExact], then
 * [allowExact], then the default for Russian numbers ([domesticDefault]). The exact lists hold canonical numbers only,
 * each once, [MAX_EXACT] in both lists together; there are no wildcards. The object is immutable: it copies the lists.
 *
 * Numbers are private: neither this class nor its errors print them.
 */
class DialRules(
    /** Russian numbers of the national plan are allowed unless denied exactly; see [isDomestic]. */
    val domesticDefault: Boolean = true,
    allowExact: List<String> = emptyList(),
    denyExact: List<String> = emptyList(),
) {
    /** Canonical numbers allowed whatever the default says, e.g. a foreign one; sorted. */
    val allowExact: List<String> = allowExact.sorted()

    /** Canonical numbers never dialled, even if also allowed; sorted. */
    val denyExact: List<String> = denyExact.sorted()

    private val allowed = this.allowExact.toSet()
    private val denied = this.denyExact.toSet()

    init {
        require(allowed.size == this.allowExact.size && denied.size == this.denyExact.size) { "Duplicate exact number" }
        require(this.allowExact.size + this.denyExact.size <= MAX_EXACT) { "Too many exact numbers" }
        require(this.allowExact.all(::isDialable) && this.denyExact.all(::isDialable)) { "Exact number is not canonical" }
    }

    /**
     * The canonical form `+` and 8…15 digits of what a person, a SIP header or the phone wrote; `null` if it is not
     * a number. Only spaces, dashes and round brackets are dropped, and `8` with ten digits becomes `+7` with them:
     * nothing else is guessed (no `00`, no bare `7`, no `tel:`, no pause or post-dial digits, no look-alike characters).
     * It does not say whether the number may be dialled: see [allows].
     */
    fun normalize(input: String): String? = canonical(input)

    /** Whether the reverse bridge may dial this [canonical] number; false for anything that is not canonical. */
    fun allows(canonical: String): Boolean = when {
        !isDialable(canonical) -> false
        canonical in denied -> false
        canonical in allowed -> true
        else -> domesticDefault && isDomestic(canonical)
    }

    override fun equals(other: Any?): Boolean = other is DialRules && domesticDefault == other.domesticDefault &&
        allowExact == other.allowExact && denyExact == other.denyExact

    override fun hashCode(): Int = 31 * (31 * domesticDefault.hashCode() + allowExact.hashCode()) + denyExact.hashCode()

    override fun toString(): String = "DialRules(redacted)"

    companion object {
        /** Both exact lists together. */
        const val MAX_EXACT = 128

        /** The longest text read as a number, in ASCII characters. */
        const val MAX_INPUT = 64

        private val CANONICAL = Regex("\\+[1-9][0-9]{7,14}")
        private const val RUSSIA = "+7"
        private const val RUSSIAN_LENGTH = 12 // `+7` and ten national digits.

        /** See [normalize]; the rules do not matter for the form of a number. */
        fun canonical(input: String): String? {
            if (input.length > MAX_INPUT) return null
            val bare = input.filterNot { it == ' ' || it == '-' || it == '(' || it == ')' }
            val number = if (bare.length == 11 && bare[0] == '8' && bare.all { it in '0'..'9' }) RUSSIA + bare.substring(1) else bare
            return number.takeIf(CANONICAL::matches)
        }

        /** A canonical number that an exact list may hold: after `+7` there are exactly ten national digits. */
        fun isDialable(canonical: String): Boolean =
            CANONICAL.matches(canonical) && (!canonical.startsWith(RUSSIA) || canonical.length == RUSSIAN_LENGTH)

        /**
         * The Russian numbering plan as a Russian operator bills it: geographic codes 3xx–5xx and the listed 8xx,
         * toll-free 800 and mobile 9xx. Kazakhstan's 6xx–7xx, premium 80x and Abkhazia's 840 and 940 are not in it.
         */
        private fun isDomestic(canonical: String): Boolean {
            if (!canonical.startsWith(RUSSIA) || canonical.length != RUSSIAN_LENGTH) return false
            val code = canonical.substring(2, 5).toInt()
            return DOMESTIC_CODES.any { code in it } && code != 840 && code != 940
        }

        private val DOMESTIC_CODES = listOf(
            300..599, 800..800, 900..999,
            810..818, 820..821, 831..831, 833..836, 841..848, 850..851, 855..857, 860..863, 865..867, 869..869, 871..873, 877..880,
        )
    }
}
