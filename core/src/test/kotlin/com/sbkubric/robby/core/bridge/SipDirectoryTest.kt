package com.sbkubric.robby.core.bridge

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SipDirectoryTest {
    @Test
    fun `all rings each office account but never Robby itself`() {
        val phone = SipAccount("office-phone", "Офис")
        val directory = SipDirectory(listOf(phone, SipAccount("robby", "Дом"), SipAccount("mobile", "Мобильный")))

        assertFalse(phone.canCallViaSim)
        assertEquals(setOf("office-phone", "mobile"), directory.recipients("all"))
    }

    @Test
    fun `only the exact login with the right may call via the SIM`() {
        val directory = SipDirectory(
            listOf(SipAccount("office", "Офис", canCallViaSim = true), SipAccount("mobile", "Мобильный"), SipAccount("desk-2", "Стол", true)),
        )

        assertTrue(directory.canCallViaSim("office"))
        assertTrue(directory.canCallViaSim("desk-2"))
        assertFalse(directory.canCallViaSim("mobile"), "No right")
        for (other in listOf("", "Office", "office ", "offic", "office2", "sip:office", "office@sip.example", "guest")) {
            assertFalse(directory.canCallViaSim(other), other)
        }
        assertFalse(SipDirectory(emptyList()).canCallViaSim("office"))
    }

    @Test
    fun `reserved logins never get the right and are never recipients, whatever an old list holds`() {
        val directory = SipDirectory(
            listOf(SipAccount("anonymous", "Аноним", canCallViaSim = true), SipAccount("robby", "Дом", true), SipAccount("mobile", "Мобильный", true)),
        )

        assertFalse(directory.canCallViaSim("anonymous"))
        assertFalse(directory.canCallViaSim("robby"))
        assertTrue(directory.canCallViaSim("mobile"))
        assertEquals(setOf("mobile"), directory.recipients("all"))
        assertEquals(emptySet(), directory.recipients("only:anonymous"))
        assertEquals(emptySet(), directory.recipients("only:mobile,anonymous"))
        assertTrue(SipDirectory.isReserved("anonymous") && SipDirectory.isReserved("robby"))
        assertFalse(SipDirectory.isReserved("mobile") || SipDirectory.isReserved("Robby") || SipDirectory.isReserved("anonymous1"))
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
