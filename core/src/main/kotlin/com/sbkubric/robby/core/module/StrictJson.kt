package com.sbkubric.robby.core.module

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException

/**
 * Just enough JSON for the two small files that come with a build: objects, arrays, strings and whole numbers. Unlike the
 * usual parsers it refuses a repeated key, which must not silently win over the first one.
 */
internal class StrictJson private constructor(private val text: String) {
    private class Malformed : Exception()

    private var at = 0

    private fun document(): Any = value().also {
        space()
        if (at != text.length) throw Malformed()
    }

    private fun value(): Any {
        space()
        return when (peek()) {
            '{' -> {
                val members = LinkedHashMap<String, Any>()
                list('}') {
                    space()
                    val key = string()
                    space()
                    take(':')
                    if (members.put(key, value()) != null) throw Malformed()
                }
                members
            }
            '[' -> ArrayList<Any>().also { items -> list(']') { items += value() } }
            '"' -> string()
            else -> number()
        }
    }

    private fun list(end: Char, item: () -> Unit) {
        at++
        space()
        if (peek() == end) {
            at++
            return
        }
        while (true) {
            item()
            space()
            if (peek() == end) {
                at++
                return
            }
            take(',')
        }
    }

    private fun string(): String {
        take('"')
        val result = StringBuilder()
        while (true) {
            when (val next = peek().also { at++ }) {
                '"' -> return result.toString()
                '\\' -> result.append(escaped())
                else -> if (next < ' ') throw Malformed() else result.append(next)
            }
        }
    }

    private fun escaped(): Char = when (val kind = peek().also { at++ }) {
        '"', '\\', '/' -> kind
        'b' -> '\b'
        'f' -> '\u000c'
        'n' -> '\n'
        'r' -> '\r'
        't' -> '\t'
        'u' -> {
            val digits = text.substring(at, minOf(at + 4, text.length))
            if (!HEX.matches(digits)) throw Malformed()
            at += 4
            digits.toInt(16).toChar()
        }
        else -> throw Malformed()
    }

    private fun number(): Long {
        val digits = NUMBER.matchAt(text, at)?.value ?: throw Malformed()
        at += digits.length
        return digits.toLongOrNull() ?: throw Malformed()
    }

    private fun peek(): Char = if (at < text.length) text[at] else throw Malformed()
    private fun take(expected: Char) = if (peek() == expected) at++ else throw Malformed()
    private fun space() {
        while (at < text.length && text[at] in " \t\r\n") at++
    }

    companion object {
        private val HEX = Regex("[0-9a-fA-F]{4}")
        private val NUMBER = Regex("-?(0|[1-9][0-9]*)")

        /** Map, List, String or Long; null if it is anything else. The files are ours and shallow, so depth is not limited. */
        fun parse(bytes: ByteArray): Any? = try {
            StrictJson(Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()).document()
        } catch (_: CharacterCodingException) {
            null
        } catch (_: Malformed) {
            null
        }
    }
}

/** An object with exactly these keys. */
internal fun Any?.fields(vararg keys: String): Map<*, *>? = (this as? Map<*, *>)?.takeIf { it.keys == keys.toSet() }
