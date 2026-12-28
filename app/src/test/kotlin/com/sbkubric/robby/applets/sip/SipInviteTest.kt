package com.sbkubric.robby.applets.sip

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * What Robby reads of an incoming INVITE: the caller's login from `From` and the number from `X-Robby-Number`.
 * The domain, the addresses and the numbers are fixtures nobody can own.
 */
class SipInviteTest {
    private val domain = "sip.example.test"
    private val number = "+73000000000"

    /** An INVITE as the SIP server sends it; [headers] replace `From` and `X-Robby-Number`. */
    private fun invite(vararg headers: String, start: String = "INVITE sip:robby@$domain SIP/2.0", body: String = "v=0\r\n"): String =
        (listOf(start, "Via: SIP/2.0/TLS 192.0.2.1:5061;branch=z9hG4bK-1", "Max-Forwards: 69") + headers +
            listOf("To: <sip:robby@$domain>", "Call-ID: private-call-id@192.0.2.7", "CSeq: 20 INVITE", "Content-Type: application/sdp"))
            .joinToString("\r\n") + "\r\n\r\n" + body

    private fun read(vararg headers: String) = SipInvite.read(invite(*headers), domain)

    private fun from(value: String) = read("From: $value", "X-Robby-Number: $number").caller
    private fun asked(value: String) = read("From: <sip:office@$domain>;tag=1", "X-Robby-Number:$value").number

    @Test
    fun `a call through the B2BUA and a direct one are read the same way`() {
        val bridged = read("From: <sip:office@$domain>;tag=as7f3", "X-Robby-Number: $number")
        val direct = read("From: \"Office phone\" <sip:office@$domain>;tag=Xq-1.~a", "X-Robby-Number: 83000000000")

        assertEquals("office" to number, bridged.caller to bridged.number)
        assertEquals("office" to "83000000000", direct.caller to direct.number, "The header's text; the rules normalize it")
    }

    @Test
    fun `the login is the user of the one SIP URI of From, with or without a display name and brackets`() {
        val accepted = listOf(
            "<sip:office@$domain>", "<sip:office@$domain>;tag=1", "sip:office@$domain", "sip:office@$domain;tag=1",
            "Office <sip:office@$domain>;tag=1", "\"Office\" <sip:office@$domain>;tag=1", "\"\" <sip:office@$domain>",
            "Office phone 2 <sip:office@$domain>;tag=1;x=y", "<sip:office@${domain.uppercase()}>;tag=1", "<sip:office@Sip.Example.Test>",
            "\"<sip:admin@$domain>\" <sip:office@$domain>;tag=1", "\"a \\\" <sip:admin@$domain> b\" <sip:office@$domain>",
            "  <sip:office@$domain>;tag=1  ", "\t<sip:office@$domain> ;tag=1", "\"sip:admin@$domain\"<sip:office@$domain>",
        )
        for (value in accepted) assertEquals("office", from(value), value)
        assertEquals("desk-2", from("<sip:desk-2@$domain>"))
        assertEquals("a", from("sip:a@$domain"))
        assertEquals("a".repeat(32), from("<sip:${"a".repeat(32)}@$domain>"))
        assertEquals("office", read("f: <sip:office@$domain>;tag=1", "X-Robby-Number: $number").caller, "The compact name")
        assertEquals("office", read("FROM : <sip:office@$domain>", "x-robby-number: $number").caller, "Names ignore the case")
    }

    @Test
    fun `reserved logins, other domains and logins that no account can have are nobody`() {
        val refused = listOf(
            "<sip:anonymous@$domain>;tag=1", "\"Office\" <sip:anonymous@$domain>", "<sip:robby@$domain>;tag=1", "sip:robby@$domain",
            "<sip:anonymous@anonymous.invalid>;tag=1", "<sip:office@sip.example.org>", "<sip:office@$domain.evil.test>",
            "<sip:office@evil.$domain>", "<sip:office@192.0.2.1>", "<sip:office@>", "<sip:office>", "<sip:@$domain>",
            "<sip:Office@$domain>", "<sip:OFFICE@$domain>", "<sip:12345@$domain>", "<sip:${"a".repeat(33)}@$domain>",
            "<sip:off_ice@$domain>", "<sip:off.ice@$domain>", "<sip:office+1@$domain>", "<sip:оffice@$domain>",
        )
        for (value in refused) assertNull(from(value), value)
    }

    @Test
    fun `an ambiguous or unusual From is nobody - nothing is guessed`() {
        val refused = listOf(
            "", " ", "office", "office@$domain", "<office@$domain>", "<sips:office@$domain>", "<tel:+73000000000>", "<SIP:office@$domain>",
            "<sip:office@$domain:5061>", "<sip:office:secret@$domain>", "<sip:admin@x@$domain>", "<sip:office@admin@$domain>",
            "<sip:office%40evil.test@$domain>", "<sip:%6fffice@$domain>", "<sip:office@$domain;transport=tls>", "<sip:office@$domain?subject=x>",
            "<sip:office@$domain>, <sip:admin@$domain>", "<sip:office@$domain>;tag=1, <sip:admin@$domain>;tag=2",
            "<sip:office@$domain> <sip:admin@$domain>", "<sip:admin@evil.test> <sip:office@$domain>", "<sip:office@$domain", "sip:office@$domain>",
            "<<sip:office@$domain>>", "< sip:office@$domain>", "<sip:office@$domain >", "<sip: office@$domain>", "<sip:office @$domain>",
            "\"Office <sip:office@$domain>", "\"Office\\\" <sip:office@$domain>", "Office: <sip:office@$domain>", "a,b <sip:office@$domain>",
            "sip:office@$domain <sip:admin@$domain>", "<sip:office@$domain>;tag", "<sip:office@$domain>;", "<sip:office@$domain>;tag=\"a,b\"",
            "<sip:office@$domain>tag=1", "<sip:office@$domain>;tag=1 x", "sip:office@$domain;tag=1;", "Иван <sip:office@$domain>",
            "\"Иван\" <sip:office@$domain>", "<sip:office@$domain>;tag=я", "<sip:office@$domain>\u00a0", "\"a\u0001\" <sip:office@$domain>",
            "<sip:office@$domain.>", "<sip:office@[2001:db8::1]>", "*",
        )
        for (value in refused) assertNull(from(value), value)
    }

    @Test
    fun `a parameter of From given twice is nobody - which of the two a server reads is not ours to guess`() {
        val refused = listOf(
            "<sip:office@$domain>;tag=a;tag=b", "<sip:office@$domain>;tag=a;tag=a", "sip:office@$domain;tag=a;tag=b",
            "<sip:office@$domain>;tag=a;x=1;tag=b", "<sip:office@$domain>;tag=a;TAG=b", "<sip:office@$domain>;x=1;tag=a;X=2",
            "\"Office\" <sip:office@$domain> ;tag=a ; tag=b",
        )
        for (value in refused) assertNull(from(value), value)
        for (value in listOf("<sip:office@$domain>;tag=a;x=a", "<sip:office@$domain>;tag=tag;x=tag", "sip:office@$domain;a=1;b=1;c=1")) {
            assertEquals("office", from(value), value)
        }
    }

    @Test
    fun `exactly one From - a second one, its compact name or a folded one is nobody`() {
        val one = "From: <sip:office@$domain>;tag=1"
        val n = "X-Robby-Number: $number"
        val refused = mapOf(
            "no From" to arrayOf(n),
            "two" to arrayOf(one, one, n),
            "two different" to arrayOf(one, "From: <sip:admin@$domain>;tag=2", n),
            "the compact name as well" to arrayOf(one, "f: <sip:admin@$domain>", n),
            "the compact name first" to arrayOf("F: <sip:admin@$domain>", n, one),
            "another case" to arrayOf(one, "FROM: <sip:office@$domain>", n),
            "an empty second one" to arrayOf(one, "from:", n),
            "folded" to arrayOf("From: \"Office\"", " <sip:office@$domain>;tag=1", n),
            "folded by a tab" to arrayOf(one, "\t;x=y", n),
        )
        for ((what, headers) in refused) {
            val invite = read(*headers)
            assertNull(invite.caller, what)
            assertEquals(number, invite.number, "$what: the number is read all the same")
        }
    }

    @Test
    fun `the number is a plus and digits only - nothing else is taken for one`() {
        for (value in listOf(number, " $number", "$number \t", "\t$number", "83000000000", "73000000000", "000", "+000", "123456789012345", "+123456789012345")) {
            assertEquals(value.trim(' ', '\t'), asked(value), value)
        }
        val refused = listOf(
            "", " ", "+", "00", "+00", "1234567890123456", "+1234567890123456", "+7 300 0000000", "+7-300-0000000", "+7(300)0000000", "8 (300) 000-00-00",
            "sip:$number@$domain", "<sip:$number@$domain>", "tel:$number", "<$number>", "\"$number\"", "$number;ext=1", "$number,1", "$number#", "*100#",
            "%2B73000000000", "+7300%30000000", "$number, +78000000000", "$number $number", "+73000000000x", "x+73000000000", "++73000000000",
            "７３０００００００００", "+7300000000０", "$number\u00a0", "\u00a0$number", "+7\u00a03000000000", "$number\u000b", "anonymous", "office",
        )
        for (value in refused) assertNull(asked(value), value)
    }

    @Test
    fun `exactly one number - a second header, a list or a folded one is no number`() {
        val from = "From: <sip:office@$domain>;tag=1"
        val refused = mapOf(
            "none" to arrayOf(from),
            "two" to arrayOf(from, "X-Robby-Number: $number", "X-Robby-Number: $number"),
            "two different" to arrayOf("X-Robby-Number: +78000000000", from, "X-Robby-Number: $number"),
            "another case" to arrayOf(from, "X-Robby-Number: $number", "x-robby-NUMBER: $number"),
            "an empty second one" to arrayOf(from, "X-Robby-Number: $number", "X-Robby-Number:"),
            "folded" to arrayOf(from, "X-Robby-Number:", " $number"),
            "folded after the number" to arrayOf(from, "X-Robby-Number: $number", " "),
        )
        for ((what, headers) in refused) {
            val invite = read(*headers)
            assertNull(invite.number, what)
            assertEquals("office", invite.caller, "$what: the caller is read all the same")
        }
    }

    @Test
    fun `only the request line and the headers before the first empty line are read`() {
        val body = "From: <sip:admin@$domain>\r\nX-Robby-Number: +78000000000\r\n\r\nFrom: <sip:admin@$domain>\r\n"
        val invite = SipInvite.read(invite("From: <sip:office@$domain>;tag=1", "X-Robby-Number: $number", body = body), domain)
        assertEquals("office" to number, invite.caller to invite.number)

        val inBodyOnly = SipInvite.read(invite(body = "From: <sip:office@$domain>\r\nX-Robby-Number: $number\r\n\r\n"), domain)
        assertEquals(null to null, inBodyOnly.caller to inBodyOnly.number)

        // Other headers do not matter, whatever they hold: neither To, nor Contact, nor an identity the caller prefers.
        val others = read(
            "Contact: <sip:admin@192.0.2.9:5060>", "P-Preferred-Identity: <sip:admin@$domain>", "P-Asserted-Identity: <sip:admin@$domain>",
            "X-Robby-Number-2: +78000000000", "X-From: <sip:admin@$domain>", "From: <sip:office@$domain>;tag=1", "Subject: a,", " folded",
            "X-Robby-Number: $number", "Remote-Party-ID: <sip:admin@$domain>",
        )
        assertEquals("office" to number, others.caller to others.number)
    }

    @Test
    fun `a message that is not a whole INVITE of ours is read as nothing`() {
        val from = "From: <sip:office@$domain>;tag=1"
        val n = "X-Robby-Number: $number"
        val good = invite(from, n)
        fun nothing(message: String, what: String) {
            val invite = SipInvite.read(message, domain)
            assertEquals(null to null, invite.caller to invite.number, what)
        }
        assertEquals("office", SipInvite.read(good, domain).caller)

        nothing("", "empty")
        nothing(good.substringBefore("\r\n\r\n"), "no end of the headers")
        nothing(good.replace("\r\n", "\n"), "bare line feeds")
        nothing(good.replace("$n\r\n", "$n\n"), "a bare line feed after the number")
        nothing(good.replace("Max-Forwards: 69\r\n", "Max-Forwards: 69\rFrom: <sip:admin@$domain>\r\n"), "a bare carriage return")
        nothing(invite(from, n, "X-Other: a\nFrom: <sip:admin@$domain>"), "a line feed inside another header")
        nothing(invite(from, n, start = "BYE sip:robby@$domain SIP/2.0"), "another method")
        nothing(invite(from, n, start = "SIP/2.0 200 OK"), "a response")
        nothing(invite(from, n, start = "INVITE sip:robby@$domain SIP/3.0"), "another version")
        nothing(invite(from, n, start = "invite sip:robby@$domain SIP/2.0"), "the method in another case")
        nothing(invite(from, n, start = " INVITE sip:robby@$domain SIP/2.0"), "a request line that begins with a space")
        nothing(invite(from, n, "no colon here"), "a line that is not a header")
        nothing(invite(from, n, ": nameless"), "a header without a name")
        nothing(invite(from, n, "X-Long: " + "a".repeat(2_048)), "a line longer than 2048 bytes")
        nothing(invite(from, n, *Array(9) { "X-Fill-$it: " + "a".repeat(2_000) }), "headers longer than 16 384 bytes")
        nothing(" \r\n$good", "a continuation before any header")

        // At the limits it is still read.
        assertEquals("office", read(from, n, "X-Long: " + "a".repeat(2_048 - "X-Long: ".length)).caller)
        assertEquals("office", read(from, n, *Array(7) { "X-Fill-$it: " + "a".repeat(2_000) }).caller)
        assertEquals("office", read(from, n, "X-Name: Иван").caller, "Other headers need not be ASCII")
        nothing(invite(from, n, "X-Long: " + "я".repeat(1_021)), "The limit is in bytes")
    }

    @Test
    fun `what was read is never printed`() {
        val invite = read("From: <sip:office@$domain>;tag=1", "X-Robby-Number: $number")
        assertFalse("office" in invite.toString() || number in invite.toString())
        assertEquals(null to null, SipInvite.UNREADABLE.caller to SipInvite.UNREADABLE.number)
    }
}
