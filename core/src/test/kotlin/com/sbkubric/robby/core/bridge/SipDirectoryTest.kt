package com.sbkubric.robby.core.bridge

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class SipDirectoryTest {
    @Test
    fun `all rings each office account but never Robby itself`() {
        val phone = SipAccount("office-phone", "Офис")
        val directory = SipDirectory(listOf(phone, SipAccount("robby", "Дом"), SipAccount("mobile", "Мобильный")))

        assertFalse(phone.canCallViaSim)
        assertEquals(setOf("office-phone", "mobile"), directory.recipients("all"))
    }

    @Test
    fun `explicit selection is distinct from all even for an account named all`() {
        val directory = SipDirectory(listOf(SipAccount("all", "Стол"), SipAccount("mobile", "Сотовый")))

        assertEquals(setOf("all"), directory.recipients("only:all"))
        assertEquals(setOf("all", "mobile"), directory.recipients("only:mobile,all"))
        for (invalid in listOf("", "only:", "only:all,", "only:all,old", "only:mobile,robby", "only:mobile,mobile", "mobile")) {
            assertEquals(emptySet(), directory.recipients(invalid), invalid)
        }
    }

    @Test
    fun `only unique accounts with names and valid server logins enter the directory`() {
        for (invalid in listOf("", "12345", "User", "a b", "a\n", "sip:a@host", "a,b", "я", "a".repeat(33))) {
            assertFailsWith<IllegalArgumentException>(invalid) { SipDirectory(listOf(SipAccount(invalid, "Стол"))) }
        }
        assertFailsWith<IllegalArgumentException> { SipDirectory(listOf(SipAccount("mobile", "  "))) }
        val desk = SipAccount("desk-1", "Работа")
        assertFailsWith<IllegalArgumentException> { SipDirectory(listOf(desk, desk.copy(canCallViaSim = true))) }
        val max = "a".repeat(32)
        assertEquals(setOf(max), SipDirectory(listOf(SipAccount(max, "Стол"))).recipients("all"))
        assertEquals(emptySet(), SipDirectory(emptyList()).recipients("all"))
    }
}
