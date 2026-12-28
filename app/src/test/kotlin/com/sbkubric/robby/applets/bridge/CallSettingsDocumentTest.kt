package com.sbkubric.robby.applets.bridge

import com.sbkubric.robby.core.bridge.DialRules
import com.sbkubric.robby.core.bridge.SipAccount
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The third version of the call settings' document: who may call through the server phone's SIM and which numbers
 * may be dialled. The numbers are fixtures nobody can own.
 */
class CallSettingsDocumentTest {
    private val key: SecretKey = KeyGenerator.getInstance("AES").generateKey()

    private val old = CallSettings(
        enabled = true,
        address = "12:34:56:78:9A:BC",
        sipPassword = "synthetic-test-password",
        accounts = listOf(SipAccount("alice", "Alice"), SipAccount("office", "Офис")),
        timeoutSeconds = 40,
    )
    private val rules = DialRules(domesticDefault = false, allowExact = listOf("+78090000000", "+4400000000"), denyExact = listOf("+79000000000"))
    private val reverse = old.copy(
        accounts = listOf(SipAccount("alice", "Alice"), SipAccount("office", "Офис", canCallViaSim = true)),
        dialRules = rules,
    )

    /** A document as some version wrote it: `RCS version | nonce | AES-GCM`, the header is AAD. */
    private fun document(version: Int, body: DataOutputStream.() -> Unit): ByteArray {
        val plain = ByteArrayOutputStream().also { DataOutputStream(it).body() }.toByteArray()
        val header = byteArrayOf('R'.code.toByte(), 'C'.code.toByte(), 'S'.code.toByte(), version.toByte())
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, key)
            updateAAD(header)
        }
        return header + cipher.iv + cipher.doFinal(plain)
    }

    private fun plaintext(document: ByteArray): ByteArray = Cipher.getInstance("AES/GCM/NoPadding").run {
        init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, document, 4, 12))
        updateAAD(document, 0, 4)
        doFinal(document, 16, document.size - 16)
    }

    /** What versions 1 and 2 wrote; the first one also had the owner's Wi-Fi after the address. */
    private fun DataOutputStream.head(settings: CallSettings, wifi: Boolean = false) {
        writeBoolean(settings.enabled)
        writeUTF(settings.address)
        if (wifi) listOf("Synthetic network", "synthetic-wifi-password").forEach(::writeUTF)
        writeUTF(settings.sipPassword)
        writeInt(settings.timeoutSeconds)
        writeInt(settings.accounts.size)
    }

    private fun documentV1(settings: CallSettings = old) = document(1) {
        head(settings, wifi = true)
        settings.accounts.forEach { writeUTF(it.login); writeUTF(it.name) }
    }

    private fun documentV2(settings: CallSettings = old) = document(2) {
        head(settings)
        settings.accounts.forEach { writeUTF(it.login); writeUTF(it.name) }
    }

    /** Version 3 by the contract, written here by hand; [tail] replaces the number rules. */
    private fun documentV3(
        settings: CallSettings = reverse,
        right: DataOutputStream.(SipAccount) -> Unit = { writeBoolean(it.canCallViaSim) },
        tail: DataOutputStream.() -> Unit = {
            writeBoolean(settings.dialRules.domesticDefault)
            writeInt(settings.dialRules.allowExact.size)
            settings.dialRules.allowExact.forEach(::writeUTF)
            writeInt(settings.dialRules.denyExact.size)
            settings.dialRules.denyExact.forEach(::writeUTF)
        },
    ) = document(3) {
        head(settings)
        settings.accounts.forEach { writeUTF(it.login); writeUTF(it.name); right(it) }
        tail()
    }

    private class Disk(private val key: SecretKey, var document: ByteArray) : CallSettingsStore.Storage {
        var writes = 0
        var failWrites = false
        override fun read() = CallSettingsDocument.open(document, key)
        override fun write(settings: CallSettings): Boolean {
            if (failWrites) throw IOException("Synthetic test storage failure")
            writes++
            document = CallSettingsDocument.seal(settings, key)
            return true
        }
        override fun clear() = error("The settings must not be lost")
    }

    private suspend fun Disk.start() = CallSettingsStore(this, Dispatchers.IO) { true }.state.first { it.loaded }

    @Test
    fun `the third version is written exactly as agreed - rights with the accounts, then the rules, sorted`() {
        val sealed = CallSettingsDocument.seal(reverse, key)

        assertEquals("RCS\u0003", sealed.copyOf(4).toString(Charsets.US_ASCII))
        assertContentEquals(plaintext(documentV3()), plaintext(sealed))
        assertEquals(listOf("+4400000000", "+78090000000"), rules.allowExact, "Lexicographic order")
        val opened = CallSettingsDocument.open(sealed, key)
        assertEquals(reverse, opened.settings)
        assertEquals(rules, opened.settings.dialRules)
        assertEquals(listOf(false, true), opened.settings.accounts.map { it.canCallViaSim })
        assertFalse(opened.outdated)
        assertEquals(reverse, CallSettingsDocument.open(documentV3(), key).settings, "And read from what the contract says")
    }

    @Test
    fun `documents of the first and the second version are read as before - nobody has the right, the rules are the default ones`() {
        for ((version, document) in listOf(1 to documentV1(), 2 to documentV2())) {
            val opened = CallSettingsDocument.open(document, key)

            assertEquals(old, opened.settings, "v$version")
            assertEquals(DialRules(), opened.settings.dialRules, "v$version")
            assertTrue(opened.settings.accounts.none { it.canCallViaSim }, "v$version")
            assertTrue(opened.outdated, "v$version is to be replaced")
        }
    }

    @Test
    fun `the first start replaces an old document by the third version once and loses nothing`() = runBlocking {
        for ((version, document) in listOf(1 to documentV1(), 2 to documentV2())) {
            val disk = Disk(key, document)

            val state = disk.start()

            assertEquals(old, state.settings, "v$version: the module, the SIP secret, the names, the logins and the timeout")
            assertFalse(state.migrationPending || state.storageError, "v$version")
            assertEquals(1, disk.writes, "v$version")
            assertEquals(3, disk.document[3], "v$version")
            assertFalse("synthetic-wifi-password" in plaintext(disk.document).toString(Charsets.ISO_8859_1), "v$version")

            val migrated = disk.document
            assertEquals(old, disk.start().settings, "v$version: the next start finds nothing to do")
            assertEquals(1, disk.writes, "v$version")
            assertContentEquals(migrated, disk.document)
        }
    }

    @Test
    fun `an old document that cannot be replaced yet is still in force and is replaced at the next start`() = runBlocking {
        val disk = Disk(key, documentV2()).apply { failWrites = true }

        val failed = disk.start()
        assertEquals(old, failed.settings)
        assertTrue(failed.migrationPending)
        assertFalse(failed.storageError)
        assertEquals(2, disk.document[3])

        disk.failWrites = false
        assertFalse(disk.start().migrationPending)
        assertEquals(3, disk.document[3])
    }

    @Test
    fun `reserved logins of an old list are dropped at reading, and nothing else is lost`() = runBlocking {
        val withReserved = old.accounts + SipAccount("anonymous", "Аноним") + SipAccount("robby", "Дом")
        val documents = mapOf(
            "v1" to document(1) { head(old.copy(accounts = withReserved), wifi = true); withReserved.forEach { writeUTF(it.login); writeUTF(it.name) } },
            "v2" to document(2) { head(old.copy(accounts = withReserved)); withReserved.forEach { writeUTF(it.login); writeUTF(it.name) } },
            "v3" to document(3) {
                head(old.copy(accounts = withReserved))
                withReserved.forEach { writeUTF(it.login); writeUTF(it.name); writeBoolean(true) }
                writeBoolean(true); writeInt(0); writeInt(0)
            },
        )
        for ((version, document) in documents) {
            val opened = CallSettingsDocument.open(document, key)

            assertEquals(listOf("alice", "office"), opened.settings.accounts.map { it.login }, version)
            assertEquals(old.copy(accounts = opened.settings.accounts), opened.settings, version)
            assertTrue(opened.outdated, "$version: the rows leave the disk as well")
            assertNull(opened.settings.validationError(), version)

            val disk = Disk(key, document)
            assertEquals(opened.settings, disk.start().settings, version)
            assertEquals(1, disk.writes, version)
            assertFalse("anonymous" in plaintext(disk.document).toString(Charsets.ISO_8859_1), version)
        }
    }

    @Test
    fun `if only reserved logins were listed the bridge is switched off, and the module and the SIP secret stay`() {
        val only = listOf(SipAccount("anonymous", "Аноним"))
        val opened = CallSettingsDocument.open(document(2) { head(old.copy(accounts = only)); writeUTF("anonymous"); writeUTF("Аноним") }, key)

        assertEquals(old.copy(enabled = false, accounts = emptyList()), opened.settings)
        assertNull(opened.settings.validationError())
        assertTrue(opened.outdated)
    }

    @Test
    fun `a document of the third version is read strictly`() {
        val broken = mapOf<String, ByteArray>(
            "a right that is neither 0 nor 1" to documentV3(right = { writeByte(2) }),
            "a default rule that is neither 0 nor 1" to documentV3 { writeByte(2); writeInt(0); writeInt(0) },
            "an enabled flag that is neither 0 nor 1" to document(3) {
                writeByte(2); writeUTF(old.address); writeUTF(old.sipPassword); writeInt(40); writeInt(0); writeBoolean(true); writeInt(0); writeInt(0)
            },
            "more allowed numbers than the limit" to documentV3 { writeBoolean(true); writeInt(129) },
            "a count that would not fit in memory" to documentV3 { writeBoolean(true); writeInt(Int.MAX_VALUE) },
            "a negative count" to documentV3 { writeBoolean(true); writeInt(-1); writeInt(0) },
            "a negative count of denied numbers" to documentV3 { writeBoolean(true); writeInt(0); writeInt(-1) },
            "more numbers in both lists than the limit" to documentV3 {
                writeBoolean(true)
                writeInt(100); repeat(100) { writeUTF("+7300" + "%07d".format(it)) }
                writeInt(29); repeat(29) { writeUTF("+7301" + "%07d".format(it)) }
            },
            "more accounts than the limit" to document(3) {
                writeBoolean(true); writeUTF(old.address); writeUTF(old.sipPassword); writeInt(40); writeInt(129)
            },
            "a number that is not canonical" to documentV3 { writeBoolean(true); writeInt(1); writeUTF("8-300-0000000"); writeInt(0) },
            "a Russian number of a wrong length" to documentV3 { writeBoolean(true); writeInt(0); writeInt(1); writeUTF("+7300000000") },
            "a number listed twice" to documentV3 { writeBoolean(true); writeInt(2); repeat(2) { writeUTF("+78090000000") }; writeInt(0) },
            "numbers out of order" to documentV3 { writeBoolean(true); writeInt(2); writeUTF("+78090000000"); writeUTF("+4400000000"); writeInt(0) },
            "a byte after the end" to documentV3 { writeBoolean(true); writeInt(0); writeInt(0); writeByte(0) },
            "no rules at all" to documentV3 { },
            "rules cut short" to documentV3 { writeBoolean(true); writeInt(1) },
            "the second version's rows under the third version's number" to document(3) {
                head(old); old.accounts.forEach { writeUTF(it.login); writeUTF(it.name) }
            },
        )
        for ((what, document) in broken) assertFails(what) { CallSettingsDocument.open(document, key) }
        // The fixture itself is good: only what each case changes makes it unreadable.
        assertEquals(reverse, CallSettingsDocument.open(documentV3(), key).settings)
    }

    @Test
    fun `the right and the rules are part of the settings, and none of them is ever printed`() {
        assertNotEquals(old, reverse)
        assertNotEquals(reverse, reverse.copy(dialRules = DialRules()))
        assertEquals(reverse, reverse.copy(dialRules = DialRules(false, listOf("+4400000000", "+78090000000"), listOf("+79000000000"))))
        assertEquals(DialRules(), CallSettings().dialRules)
        assertEquals("CallSettings(redacted)", reverse.toString())
        assertFalse(reverse.dialRules.toString().any { it.isDigit() })
    }

    @Test
    fun `a new revision of the settings carries its own rights - saving one replaces the object the bridge holds`() = runBlocking {
        val disk = Disk(key, CallSettingsDocument.seal(old, key))
        val store = CallSettingsStore(disk, Dispatchers.IO) { true }
        val opened = store.state.first { it.loaded }
        val before = store.settings.value

        assertEquals(CallSettingsStore.SaveResult.SAVED, store.save(opened.revision, reverse))

        assertEquals(reverse, store.settings.value)
        assertFalse(store.settings.value === before, "`configured` of the running bridge turns false: its rights are revoked")
        assertEquals(CallSettingsStore.SaveResult.STALE, store.save(opened.revision, old), "An editor of the previous revision")
        assertEquals(reverse, CallSettingsDocument.open(disk.document, key).settings)
    }
}
