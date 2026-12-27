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

class SipDirectory(accounts: List<SipAccount>) {
    private val byLogin = accounts.associateBy { it.login }

    init {
        require(byLogin.size == accounts.size) { "Duplicate SIP login" }
    }

    /** A scenario stores `all` or `only:login,login`. Empty means fail the whole action, never broaden it. */
    fun recipients(selection: String): Set<String> {
        if (selection == "all") return byLogin.keys - "robby"
        if (!selection.startsWith("only:")) return emptySet()
        val selected = mutableSetOf<String>()
        for (login in selection.removePrefix("only:").splitToSequence(',')) {
            if (login == "robby" || login !in byLogin || !selected.add(login)) return emptySet()
        }
        return selected
    }
}
