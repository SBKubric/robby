package com.sbkubric.robby.core.module

/** `X.Y.Z` or `X.Y.Z-rcN`. The release follows every candidate of its triple. */
class FirmwareVersion private constructor(private val text: String, private val order: Long) : Comparable<FirmwareVersion> {
    override fun compareTo(other: FirmwareVersion): Int = order.compareTo(other.order)
    override fun equals(other: Any?): Boolean = other is FirmwareVersion && other.order == order
    override fun hashCode(): Int = order.hashCode()
    override fun toString(): String = text

    companion object {
        private const val RELEASE = 99
        private const val NUMBER = "(0|[1-9][0-9]?)"
        private val FORM = Regex("""(0|[1-9][0-9]{0,3})\.$NUMBER\.$NUMBER(?:-rc([1-9][0-9]?))?""")

        /** Null for anything but the canonical form. */
        fun parse(text: String): FirmwareVersion? {
            val (major, minor, patch, candidate) = (FORM.matchEntire(text) ?: return null).destructured
            val last = if (candidate.isEmpty()) RELEASE else candidate.toInt().also { if (it == RELEASE) return null }
            return FirmwareVersion(text, ((major.toLong() * 100 + minor.toInt()) * 100 + patch.toInt()) * 100 + last)
        }

        /** Stands for a module that has not named its firmware; no image has it. */
        val UNKNOWN: FirmwareVersion = checkNotNull(parse("0.0.0"))
    }
}
