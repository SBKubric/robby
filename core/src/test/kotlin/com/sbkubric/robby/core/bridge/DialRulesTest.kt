package com.sbkubric.robby.core.bridge

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Which numbers the reverse bridge may dial. The numbers are fixtures that nobody can own: an area code and zeros.
 */
class DialRulesTest {
    /** Seven and eight zeros, as in the contract's table of examples. */
    private val z = "0000000"
    private val k = "00000000"
    private val rules = DialRules()

    /** The verdict for what a person or a header wrote: `null` if it is not a number at all. */
    private fun DialRules.verdict(input: String): Boolean? = normalize(input)?.let(::allows)

    @Test
    fun `brackets, dashes, spaces and the leading 8 give the same canonical number, allowed by the default rule`() {
        assertEquals("+7300$z", rules.normalize("+7 (300) $z"))
        assertEquals("+7300$z", rules.normalize("8-300-$z"))
        assertEquals("+7300$z", rules.normalize("+7300$z"))
        assertTrue(rules.allows("+7300$z"))
    }

    @Test
    fun `the codec's vector number is a number, but no rule allows it`() {
        assertEquals("+70000000000", rules.normalize("+70000000000"))
        assertFalse(rules.allows("+70000000000"))
    }

    @Test
    fun `toll-free 800 and city numbers written with 8 are allowed`() {
        assertEquals("+7800$z", rules.normalize("8-800-$z"))
        assertEquals("+7800$z", rules.normalize("+7800$z"))
        assertTrue(rules.allows("+7800$z"))
        assertEquals("+7495$z", rules.normalize("8 (495) $z"))
        assertTrue(rules.allows("+7495$z"))
        assertEquals(true, rules.verdict("8-800-$z"))
    }

    @Test
    fun `premium 809, Abkhazia, Kazakhstan and other countries are denied by default and open to an exact exception`() {
        val denied = listOf("8-809-$z", "+7840$z", "+7940$z", "+7700$z", "+44$k", "+7 701 $z", "+7 940 $z", "+7 840 $z")
        for (input in denied) assertEquals(false, rules.verdict(input), input)

        for (input in denied) {
            val canonical = checkNotNull(rules.normalize(input))
            val excepted = DialRules(allowExact = listOf(canonical))
            assertTrue(excepted.allows(canonical), input)
            assertFalse(excepted.allows(canonical.dropLast(1) + "1"), "No wildcard: $input")
        }
    }

    @Test
    fun `a denied exact number stays denied even if it is also allowed`() {
        val number = "+7900$z"
        assertTrue(rules.allows(number))
        assertFalse(DialRules(denyExact = listOf(number)).allows(number))
        assertFalse(DialRules(allowExact = listOf(number), denyExact = listOf(number)).allows(number))
        assertTrue(DialRules(denyExact = listOf(number)).allows("+7901$z"))
    }

    @Test
    fun `short numbers, numbers without a plus, look-alike characters and anything after the number are not numbers`() {
        val notNumbers = listOf(
            "000", "7300$z", "+7\u00a0300$z", "+7300$z;0", "495$z", "7495$z", "9$z", "", " ", "+", "+7", "++7300$z",
            "tel:+7300$z", "007300$z", "+7300$z,1", "+7300${z}p1", "*100#", "+7300$z#", "+0300$z", "＋7300$z", "+7300０000000",
            "+7\t300$z", "+7300$z\n", "8300${z}0", "+1234567", "+1234567890123456", "x".repeat(65),
        )
        for (input in notNumbers) assertNull(rules.normalize(input), input)
        for (input in notNumbers) assertFalse(rules.allows(input), input)
    }

    @Test
    fun `input is at most 64 characters and the canonical number has 8 to 15 digits`() {
        assertEquals("+7300$z", rules.normalize(" ".repeat(52) + "+7300$z"))
        assertNull(rules.normalize(" ".repeat(53) + "+7300$z"))
        assertEquals("+12345678", rules.normalize("+12345678"))
        assertEquals("+123456789012345", rules.normalize("+123456789012345"))
    }

    @Test
    fun `plus seven needs ten national digits before any list is read`() {
        for (number in listOf("+7300000000", "+73000000000".plus("0"))) {
            assertFalse(DialRules().allows(number), number)
            assertFailsWith<IllegalArgumentException>(number) { DialRules(allowExact = listOf(number)) }
        }
    }

    @Test
    fun `the default follows the Russian numbering plan - only Abkhazia is taken out of it`() {
        val allowed = listOf(300, 336, 365, 495, 599, 800, 810, 818, 820, 821, 831, 833, 836, 841, 848, 850, 851, 855, 857, 860, 863, 865, 867, 869, 871, 873, 877, 880, 900, 939, 941, 978, 999)
        val denied = listOf(100, 299, 600, 700, 701, 799, 801, 809, 819, 822, 830, 832, 837, 840, 849, 852, 854, 858, 859, 864, 868, 870, 874, 876, 881, 899, 940)
        for (code in allowed) assertTrue(rules.allows("+7$code$z"), "$code")
        for (code in denied) assertFalse(rules.allows("+7$code$z"), "$code")
    }

    @Test
    fun `without the default rule only the exact numbers are allowed`() {
        val only = DialRules(domesticDefault = false, allowExact = listOf("+7495$z", "+44$k"))
        assertTrue(only.allows("+7495$z"))
        assertTrue(only.allows("+44$k"))
        assertFalse(only.allows("+7300$z"))
        assertFalse(only.allows("+7800$z"))
    }

    @Test
    fun `exact lists hold canonical numbers only, each once, 128 in all, and are copied`() {
        assertFailsWith<IllegalArgumentException> { DialRules(allowExact = listOf("8-300-$z")) }
        assertFailsWith<IllegalArgumentException> { DialRules(denyExact = listOf("+7 300 $z")) }
        assertFailsWith<IllegalArgumentException> { DialRules(allowExact = listOf("000")) }
        assertFailsWith<IllegalArgumentException> { DialRules(allowExact = listOf("+7300$z", "+7300$z")) }
        assertFailsWith<IllegalArgumentException> { DialRules(denyExact = listOf("+7300$z", "+7300$z")) }

        fun numbers(range: IntRange) = range.map { "+7300" + "%07d".format(it) }
        assertEquals(128, DialRules(allowExact = numbers(0..99), denyExact = numbers(100..127)).run { allowExact.size + denyExact.size })
        assertFailsWith<IllegalArgumentException> { DialRules(allowExact = numbers(0..99), denyExact = numbers(100..128)) }
        assertEquals(128, DialRules.MAX_EXACT)

        val source = mutableListOf("+7809$z")
        val copied = DialRules(allowExact = source)
        source.clear()
        assertTrue(copied.allows("+7809$z"))
        assertEquals(listOf("+7809$z"), copied.allowExact)
    }

    @Test
    fun `rules with the same numbers are equal whatever the order, and never print a number`() {
        val one = DialRules(false, listOf("+7809$z", "+44$k"), listOf("+7900$z"))
        val other = DialRules(false, listOf("+44$k", "+7809$z"), listOf("+7900$z"))
        assertEquals(one, other)
        assertEquals(one.hashCode(), other.hashCode())
        assertEquals(listOf("+44$k", "+7809$z"), one.allowExact, "Sorted, as the settings document stores them")
        assertNotEquals(one, DialRules(true, listOf("+7809$z", "+44$k"), listOf("+7900$z")))
        assertNotEquals(one, DialRules(false, listOf("+7809$z"), listOf("+7900$z")))
        assertEquals(DialRules(), DialRules())
        assertFalse(one.toString().any { it.isDigit() })
        val refused = assertFailsWith<IllegalArgumentException> { DialRules(allowExact = listOf("+7300$z", "+7300$z")) }
        assertFalse(refused.message.orEmpty().any { it.isDigit() })
    }
}
