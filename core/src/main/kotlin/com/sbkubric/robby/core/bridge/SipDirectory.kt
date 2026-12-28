package com.sbkubric.robby.core.bridge

/** An entry in Robby's SIP directory, never a credential. */
data class SipAccount(val login: String, val name: String, val canCallViaSim: Boolean = false) {
    init {
        // Same user part as infra/sip/flexisip/reload-accounts.sh; digits alone route to the B2BUA.
        require(LOGIN.matches(login) && !login.all { it.isDigit() }) { "Invalid SIP login" }
        require(name.isNotBlank()) { "Empty SIP account name" }
    }

    private companion object {
        val LOGIN = Regex("[a-z0-9-]{1,32}")
    }
}

/**
 * The accounts of one revision of the call settings: who is rung by the bridge and who may call through the server
 * phone's SIM. The reserved logins are nobody's: `robby` is the server phone itself, and `anonymous` is what the SIP
 * server lets through for a caller who hides. The settings neither accept nor store them; if a list still has one,
 * it is not a recipient and has no right.
 */
class SipDirectory(accounts: List<SipAccount>) {
    private val byLogin = accounts.associateBy { it.login }

    init {
        require(byLogin.size == accounts.size) { "Duplicate SIP login" }
    }

    /** Whether the account with exactly this [login] may call through the server phone's SIM (the reverse bridge). */
    fun canCallViaSim(login: String): Boolean = !isReserved(login) && byLogin[login]?.canCallViaSim == true

    /** A scenario stores `all` or `only:login,login`. Empty means fail the whole action, never broaden it. */
    fun recipients(selection: String): Set<String> {
        if (selection == "all") return byLogin.keys - RESERVED
        if (!selection.startsWith("only:")) return emptySet()
        val selected = mutableSetOf<String>()
        for (login in selection.removePrefix("only:").splitToSequence(',')) {
            if (isReserved(login) || login !in byLogin || !selected.add(login)) return emptySet()
        }
        return selected
    }

    companion object {
        private val RESERVED = setOf("anonymous", "robby")

        /** A login no account of the directory may have. */
        fun isReserved(login: String): Boolean = login in RESERVED
    }
}
