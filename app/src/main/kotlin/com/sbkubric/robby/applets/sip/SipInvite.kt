package com.sbkubric.robby.applets.sip

import com.sbkubric.robby.core.bridge.SipAccount
import com.sbkubric.robby.core.bridge.SipDirectory

/**
 * All that Robby reads of an incoming INVITE, and all that it keeps of one: the login of the caller from `From` and
 * the text of `X-Robby-Number`. Each is `null` unless the message has exactly one such header and it is written
 * the one plain way. Nothing is guessed and nothing else is looked at: not `To`, `Contact`, an identity the caller
 * asks for, or the body.
 *
 * [caller] is only what the message says. Whether to believe it is decided by the connection the message came over:
 * the SIP server lets an account use nobody's login but its own.
 */
internal class SipInvite private constructor(
    /** A login that an account may have: of the given domain, not reserved. */
    val caller: String?,
    /** A plus, if any, and 3 to 15 digits, as the header has them; the number rules decide what number it is. */
    val number: String?,
) {
    /** Logins and numbers are private: they are never printed. */
    override fun toString(): String = "SipInvite(redacted)"

    companion object {
        /** The request line and the headers, without the empty line that ends them. */
        const val MAX_HEAD_BYTES = 16_384
        const val MAX_LINE_BYTES = 2_048

        /** A message that is not a whole INVITE of ours. */
        val UNREADABLE = SipInvite(null, null)

        private const val END_OF_HEAD = "\r\n\r\n"
        private val REQUEST_LINE = Regex("INVITE [!-~]+ SIP/2\\.0")
        private val HEADER_NAME = Regex("[A-Za-z0-9.!%*_+`'~-]+")
        private val NUMBER = Regex("\\+?[0-9]{3,15}")
        private const val TOKEN = "[A-Za-z0-9.!%*_+`'~-]+"
        private val PARAMS = Regex("(?:[ \\t]*;[ \\t]*$TOKEN=$TOKEN)*")
        /** The name of each parameter of a text that [PARAMS] matches; names ignore the case. */
        private val PARAM_NAME = Regex(";[ \\t]*($TOKEN)=")
        private val DISPLAY_TOKENS = Regex("(?:$TOKEN[ \\t]*)*")
        private val ADDRESS = Regex("sip:([^@<>;?:%, \\t\"]+)@([A-Za-z0-9.-]+)")

        /** [message] is the whole message as it came; [domain] is the one the accounts belong to. */
        fun read(message: String, domain: String): SipInvite {
            val end = message.indexOf(END_OF_HEAD)
            if (end < 0 || end > MAX_HEAD_BYTES) return UNREADABLE
            val head = message.substring(0, end)
            if (head.utf8Size() > MAX_HEAD_BYTES) return UNREADABLE
            val lines = head.split("\r\n")
            // A lone CR or LF is a line break to some parsers and not to others: such a message means nothing here.
            if (lines.any { '\r' in it || '\n' in it || it.utf8Size() > MAX_LINE_BYTES }) return UNREADABLE
            if (!REQUEST_LINE.matches(lines.first())) return UNREADABLE

            val from = Field()
            val number = Field()
            var last: Field? = null
            for (line in lines.drop(1)) {
                if (line.isEmpty() || line[0] == ' ' || line[0] == '\t') {
                    // A continuation of the header before it. Ours are never read from pieces.
                    last?.folded = true
                    continue
                }
                val colon = line.indexOf(':')
                if (colon < 0) return UNREADABLE
                val name = line.substring(0, colon).trimEnd(' ', '\t')
                if (!HEADER_NAME.matches(name)) return UNREADABLE
                last = when (name.lowercase()) {
                    "from", "f" -> from
                    "x-robby-number" -> number
                    else -> null
                }
                last?.add(line.substring(colon + 1))
            }
            return SipInvite(
                caller = from.single()?.let { login(it, domain) },
                number = number.single()?.takeIf(NUMBER::matches),
            )
        }

        /** One header by any of its names: how many there were and what the only one holds. */
        private class Field {
            private var count = 0
            private var value: String? = null
            var folded = false

            fun add(text: String) {
                count++
                value = text
            }

            /** The value without the spaces and tabs around it, if it is the only one, whole and plain ASCII. */
            fun single(): String? = value?.takeIf { count == 1 && !folded }?.trim(' ', '\t')
                ?.takeIf { text -> text.all { it == '\t' || it in ' '..'~' } }
        }

        /**
         * The login of `[display name] <sip:login@domain>[;param=value…]` or of bare `sip:login@domain[;param=value…]`.
         * The display name is skipped as what it is, a quoted string or words; it is never searched for an address.
         */
        private fun login(from: String, domain: String): String? {
            var rest = from
            val bracketed: Boolean
            if (rest.startsWith("sip:")) {
                bracketed = false
            } else {
                rest = if (rest.startsWith('"')) afterQuoted(rest) ?: return null else rest.substring(DISPLAY_TOKENS.matchAt(rest, 0)!!.value.length)
                if (!rest.startsWith('<')) return null
                rest = rest.substring(1)
                bracketed = true
            }
            val address = ADDRESS.matchAt(rest, 0) ?: return null
            rest = rest.substring(address.value.length)
            if (bracketed) {
                if (!rest.startsWith('>')) return null
                rest = rest.substring(1)
            }
            if (!PARAMS.matches(rest)) return null
            // A parameter given twice (`;tag=a;tag=b`) is read one way by one parser and another way by the next.
            val names = PARAM_NAME.findAll(rest).map { it.groupValues[1].lowercase() }.toList()
            if (names.toSet().size != names.size) return null
            val (login, host) = address.destructured
            if (!host.equals(domain, ignoreCase = true) || SipDirectory.isReserved(login)) return null
            return login.takeIf(::isLogin)
        }

        /** What follows a quoted string and the spaces after it; `null` if the string does not end. */
        private fun afterQuoted(text: String): String? {
            var i = 1
            while (i < text.length) {
                when (text[i]) {
                    '\\' -> i++
                    '"' -> return text.substring(i + 1).trimStart(' ', '\t')
                }
                i++
            }
            return null
        }

        private fun isLogin(login: String): Boolean = try {
            SipAccount(login, "caller")
            true
        } catch (_: IllegalArgumentException) {
            false
        }

        private fun String.utf8Size(): Int = if (all { it.code < 0x80 }) length else encodeToByteArray().size
    }
}
