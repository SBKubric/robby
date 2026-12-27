package com.sbkubric.robby.core.module

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class RunningFirmwareTest {
    private fun named(version: String, sha: String) =
        RunningFirmware.Named(FirmwareIdentity(assertNotNull(FirmwareVersion.parse(version)), 5_000, sha)).line()

    @Test
    fun `a named firmware is its version and the first eight digits of its sum`() {
        assertEquals("Прошивка модуля: 0.2.0-rc1 · b4a458ee", named("0.2.0-rc1", "b4a458ee" + "0".repeat(56)))
        assertEquals("Прошивка модуля: 1.10.0 · 00abcdef", named("1.10.0", "00ABCDEF" + "f".repeat(56)))
    }

    @Test
    fun `nothing known and nothing named are told apart`() {
        assertEquals("Прошивка модуля: нет данных", RunningFirmware.Unknown.line())
        assertEquals("Прошивка модуля: не сообщает версию", RunningFirmware.Unnamed.line())
    }
}
