package com.sbkubric.robby.applets.bridge

import com.sbkubric.robby.core.bridge.SipAccount
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class CallSettingsStoreTest {
    @Test
    fun encryptedDocumentCanBeRestoredButNotModified() {
        val key = KeyGenerator.getInstance("AES").generateKey()
        val document = CallSettingsDocument.seal(configured, key)
        val opened = CallSettingsDocument.open(document, key)
        assertEquals(configured, opened.settings)
        assertFalse(opened.outdated)
        document[document.lastIndex] = (document.last().toInt() xor 1).toByte()
        assertFailsWith<AEADBadTagException> { CallSettingsDocument.open(document, key) }
    }

    @Test
    fun resetClearsThePersistedSettingsAndRejectsAnOlderEditor() = runBlocking {
        val storage = MemoryStorage(configured)
        val store = store(storage)
        val opened = store.state.first { it.loaded }
        assertEquals(configured, store.settings.value)

        store.reset()

        assertNull(storage.current)
        assertNull(store.settings.value)
        assertEquals(CallSettingsStore.SaveResult.STALE, store.save(opened.revision, configured))
        assertNull(store.settings.value)
    }

    @Test
    fun aNewModuleCannotBeSavedAfterItBecomesUnavailableEvenInADisabledDraft() = runBlocking {
        val storage = MemoryStorage(null)
        val store = CallSettingsStore(storage, Dispatchers.IO) { false }
        val opened = store.state.first { it.loaded }

        assertEquals(CallSettingsStore.SaveResult.MODULE_UNAVAILABLE, store.save(opened.revision, configured.copy(enabled = false)))
        assertNull(storage.current)
        assertNull(store.settings.value)
    }

    @Test
    fun aDisableThatIsNotSavedChangesNothing() = runBlocking {
        val storage = MemoryStorage(configured).apply { failWrites = true }
        val store = store(storage)
        val opened = store.state.first { it.loaded }

        assertEquals(CallSettingsStore.SaveResult.NOT_SAVED, store.save(opened.revision, configured.copy(enabled = false)))
        assertEquals(configured, storage.current)
        assertEquals(configured, store.settings.value, "What the disk holds is what is in force")
        assertEquals(opened, store.state.value, "The owner may press the button again")
        storage.failWrites = false
        assertEquals(CallSettingsStore.SaveResult.SAVED, store.save(opened.revision, configured.copy(enabled = false)))
        assertEquals(configured.copy(enabled = false), store.settings.value)
    }

    @Test
    fun aSaveThatFailsSlowlyDoesNotInterruptTheRunningBridge() = runBlocking {
        val storage = MemoryStorage(configured).apply { failWrites = true }
        val store = store(storage)
        val opened = store.state.first { it.loaded }
        val running = store.settings.value
        var during: CallSettings? = null
        storage.beforeWrite = { during = store.settings.value }

        assertEquals(CallSettingsStore.SaveResult.NOT_SAVED, store.save(opened.revision, configured.copy(timeoutSeconds = 7)))
        assertSame(running, during, "The bridge runs for as long as these very settings are in force")
        assertSame(running, store.settings.value)
    }

    @Test
    fun aRestrictionThatCannotBeSavedLeavesTheNewSettingsAndSaysWhy() = runBlocking {
        val access = AtomicBoolean(true)
        val storage = MemoryStorage(null)
        storage.afterWrite = { access.set(false); storage.failWrites = true }
        val store = CallSettingsStore(storage, Dispatchers.IO, awakeAllowed = access::get) { true }

        assertEquals(CallSettingsStore.SaveResult.BATTERY_RESTRICTED, store.save(store.state.first { it.loaded }.revision, configured))
        assertEquals(configured, storage.current)
        assertEquals(configured, store.state.value.settings)
        assertFalse(store.state.value.storageError)
    }

    @Test
    fun aDocumentLostInTheWritingIsNotTrustedAnyMore() = runBlocking {
        val storage = MemoryStorage(configured).apply { afterWrite = { error("Synthetic: it reads back differently") } }
        val store = store(storage)
        val opened = store.state.first { it.loaded }

        assertEquals(CallSettingsStore.SaveResult.STORAGE_ERROR, store.save(opened.revision, configured.copy(enabled = false)))
        assertNull(storage.current)
        assertNull(store.settings.value)
    }

    @Test
    fun theFirstStartRemovesTheWirelessNetworkFromTheDiskAndKeepsEverythingElse() = runBlocking {
        val key = KeyGenerator.getInstance("AES").generateKey()
        val storage = DocumentStorage(key, documentV1(key, ssid = "Synthetic network", wifiPassword = "synthetic-wifi-password"))
        assertTrue("synthetic-wifi-password" in storage.plaintext() && "Synthetic network" in storage.plaintext())

        val store = CallSettingsStore(storage, Dispatchers.IO) { true }
        assertEquals(configured, store.state.first { it.loaded }.settings)
        assertEquals(configured, store.settings.value)
        assertEquals(1, storage.writes)
        assertEquals("RCS\u0003", storage.document.copyOf(4).toString(Charsets.US_ASCII))
        assertFalse("synthetic-wifi-password" in storage.plaintext() || "Synthetic network" in storage.plaintext())

        // The next start finds nothing to do.
        val migrated = storage.document
        assertEquals(configured, CallSettingsStore(storage, Dispatchers.IO) { true }.state.first { it.loaded }.settings)
        assertEquals(1, storage.writes)
        assertContentEquals(migrated, storage.document)
    }

    @Test
    fun aFailedMigrationKeepsTheBridgeAndIsRepeatedOnTheNextStart() = runBlocking {
        val key = KeyGenerator.getInstance("AES").generateKey()
        val storage = DocumentStorage(key, documentV1(key, ssid = "", wifiPassword = "")).apply { failWrites = true }
        val failed = CallSettingsStore(storage, Dispatchers.IO) { true }.state.first { it.loaded }
        assertEquals(configured, failed.settings)
        assertFalse(failed.storageError)
        assertTrue(failed.migrationPending, "The owner must see that the old document is still there")
        storage.failWrites = false
        val next = CallSettingsStore(storage, Dispatchers.IO) { true }.state.first { it.loaded }
        assertEquals(configured, next.settings)
        assertFalse(next.migrationPending)
        assertEquals(3, storage.document[3])
    }

    @Test
    fun savingTheSameSettingsAgainFinishesTheMigration() = runBlocking {
        val key = KeyGenerator.getInstance("AES").generateKey()
        val storage = DocumentStorage(key, documentV1(key, ssid = "", wifiPassword = "")).apply { failWrites = true }
        val store = CallSettingsStore(storage, Dispatchers.IO) { true }
        val opened = store.state.first { it.loaded }
        // Still impossible: nothing is lost, and the state goes on saying so.
        assertEquals(CallSettingsStore.SaveResult.SAVED, store.save(opened.revision, configured))
        assertEquals(configured, store.settings.value)
        assertTrue(store.state.value.migrationPending)
        storage.failWrites = false
        assertEquals(CallSettingsStore.SaveResult.SAVED, store.save(store.state.value.revision, configured))
        assertFalse(store.state.value.migrationPending)
        assertEquals(configured, store.settings.value)
        assertEquals(3, storage.document[3])
    }

    @Test
    fun theVersionOfADocumentCannotBeForged() {
        val key = KeyGenerator.getInstance("AES").generateKey()
        for ((document, version) in listOf(documentV1(key, "net", "secret") to 2, CallSettingsDocument.seal(configured, key) to 1)) {
            document[3] = version.toByte()
            assertFailsWith<AEADBadTagException> { CallSettingsDocument.open(document, key) }
            document[3] = 4
            assertFailsWith<IllegalStateException> { CallSettingsDocument.open(document, key) }
        }
    }

    @Test
    fun theBridgeIsNotEnabledWhileAndroidMayPutTheAppToSleep() = runBlocking {
        val storage = MemoryStorage(null)
        val store = CallSettingsStore(storage, Dispatchers.IO, awakeAllowed = { false }) { true }
        val opened = store.state.first { it.loaded }

        assertEquals(CallSettingsStore.SaveResult.BATTERY_RESTRICTED, store.save(opened.revision, configured))
        assertNull(storage.current)
        assertEquals(CallSettingsStore.SaveResult.SAVED, store.save(opened.revision, configured.copy(enabled = false)))
        assertEquals(configured.copy(enabled = false), storage.current)
    }

    @Test
    fun aRestrictionDuringWriteCannotPublishAnEnabledBridge() = runBlocking {
        val access = AtomicBoolean(true)
        val storage = MemoryStorage(null).apply { afterWrite = { access.set(false) } }
        val store = CallSettingsStore(storage, Dispatchers.IO, awakeAllowed = access::get) { true }
        val opened = store.state.first { it.loaded }

        assertEquals(CallSettingsStore.SaveResult.BATTERY_RESTRICTED, store.save(opened.revision, configured))
        assertEquals(configured.copy(enabled = false), store.settings.value)
        assertEquals(configured.copy(enabled = false), storage.current)
    }

    private fun store(storage: MemoryStorage) = CallSettingsStore(storage, Dispatchers.IO) { true }

    private class MemoryStorage(var current: CallSettings?) : CallSettingsStore.Storage {
        var failWrites = false
        var beforeWrite: () -> Unit = {}
        var afterWrite: () -> Unit = {}
        override fun read() = current?.let { CallSettingsStore.Stored(it, outdated = false) }
        override fun write(settings: CallSettings): Boolean {
            beforeWrite()
            if (failWrites) throw CallSettingsStore.NotSaved(IOException("Synthetic test storage failure"))
            current = settings
            afterWrite()
            return true
        }
        override fun clear() { current = null }
    }

    /** What the previous version left on the disk, written from its format: `RCS 1 | nonce | AES-GCM`, the header is AAD. */
    private fun documentV1(key: SecretKey, ssid: String, wifiPassword: String, timeoutSeconds: Int = configured.timeoutSeconds): ByteArray {
        val body = ByteArrayOutputStream().also { bytes ->
            DataOutputStream(bytes).run {
                writeBoolean(configured.enabled)
                listOf(configured.address, ssid, wifiPassword, configured.sipPassword).forEach(::writeUTF)
                writeInt(timeoutSeconds)
                writeInt(configured.accounts.size)
                configured.accounts.forEach { listOf(it.login, it.name).forEach(::writeUTF) }
            }
        }.toByteArray()
        val header = byteArrayOf('R'.code.toByte(), 'C'.code.toByte(), 'S'.code.toByte(), 1)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, key)
            updateAAD(header)
        }
        return header + cipher.iv + cipher.doFinal(body)
    }

    /** The file as the Android storage keeps it: one sealed document. */
    private class DocumentStorage(private val key: SecretKey, var document: ByteArray) : CallSettingsStore.Storage {
        var failWrites = false
        var writes = 0
        override fun read() = CallSettingsDocument.open(document, key)
        override fun write(settings: CallSettings): Boolean {
            if (failWrites) throw IOException("Synthetic test storage failure")
            writes++
            document = CallSettingsDocument.seal(settings, key)
            return true
        }
        override fun clear() = error("The settings must not be lost")

        fun plaintext(): String = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, document, 4, 12))
            updateAAD(document, 0, 4)
            doFinal(document, 16, document.size - 16).toString(Charsets.ISO_8859_1)
        }
    }

    private class Keys(var key: SecretKey?) : CallSettingsFile.Keys {
        override fun find() = key
        override fun create(): SecretKey = KeyGenerator.getInstance("AES").generateKey().also { key = it }
        override fun delete() { key = null }
    }

    private fun onDisk(test: suspend (File, SecretKey, CallSettingsFile) -> Unit) = runBlocking {
        val folder = Files.createTempDirectory("robby-settings").toFile()
        try {
            val key = KeyGenerator.getInstance("AES").generateKey()
            test(folder, key, CallSettingsFile(File(folder, NAME), Keys(key)))
        } finally {
            folder.deleteRecursively()
        }
    }

    private suspend fun CallSettingsFile.start() = CallSettingsStore(this, Dispatchers.IO) { true }.state.first { it.loaded }

    /** Whether any file of the folder still holds a document with the network's password. */
    private fun File.networkRemains(key: SecretKey): Boolean = walk().filter { it.isFile }
        .any { file -> runCatching { CallSettingsDocument.open(file.readBytes(), key).outdated }.getOrDefault(true) }

    @Test
    fun afterTheFirstStartNoFileOfThePreviousVersionIsLeft() {
        for (left in listOf(listOf(""), listOf("", ".new"), listOf("", ".bak"), listOf(".bak"), listOf("", ".bak", ".new"))) {
            onDisk { folder, key, storage ->
                left.forEach { File(folder, NAME + it).writeBytes(documentV1(key, "Synthetic network", "synthetic-wifi-password")) }
                assertTrue(folder.networkRemains(key))
                val state = storage.start()
                assertEquals(configured, state.settings, "$left")
                assertFalse(state.migrationPending, "$left")
                assertEquals(listOf(NAME), folder.list()?.toList(), "$left")
                assertFalse(folder.networkRemains(key), "$left")
                assertEquals(configured, storage.start().settings)
            }
        }
    }

    @Test
    fun anOldFileThatCannotBeRemovedIsReportedAndRemovedLater() {
        for (stuck in listOf(".new", ".bak")) onDisk { folder, key, storage ->
            val document = if (stuck == ".new") documentV1(key, "net", "secret") else CallSettingsDocument.seal(configured, key)
            File(folder, NAME).writeBytes(document)
            // Neither File.delete() nor a move over a file can deal with a directory that is not empty.
            File(folder, NAME + stuck).mkdir()
            val obstacle = File(folder, "$NAME$stuck/old").apply { writeBytes(documentV1(key, "net", "secret")) }
            val state = storage.start()
            assertEquals(configured, state.settings, stuck)
            assertFalse(state.storageError, stuck)
            assertTrue(state.migrationPending, stuck)
            assertTrue(folder.networkRemains(key))

            obstacle.delete()
            assertFalse(storage.start().migrationPending, stuck)
            assertFalse(folder.networkRemains(key), stuck)
        }
    }

    /** A document of either version that can be told from another one by its timeout. */
    private fun document(version: Int, key: SecretKey, timeoutSeconds: Int) =
        if (version == 1) documentV1(key, "net", "secret", timeoutSeconds)
        else CallSettingsDocument.seal(configured.copy(timeoutSeconds = timeoutSeconds), key)

    @Test
    fun aReadableDocumentIsNeverReplacedByItsBackup() {
        for (main in 1..2) for (old in 1..2) onDisk { folder, key, storage ->
            File(folder, NAME).writeBytes(document(main, key, timeoutSeconds = 11))
            File(folder, "$NAME.bak").writeBytes(document(old, key, timeoutSeconds = 22))
            repeat(2) {
                val state = storage.start()
                assertEquals(11, state.settings?.timeoutSeconds, "main v$main, backup v$old")
                assertFalse(state.migrationPending || state.storageError, "main v$main, backup v$old")
                assertEquals(listOf(NAME), folder.list()?.toList(), "main v$main, backup v$old")
                assertFalse(folder.networkRemains(key), "main v$main, backup v$old")
            }
        }
    }

    @Test
    fun aBackupReplacesAMissingOrABrokenDocumentOnly() {
        for (broken in listOf(false, true)) for (old in 1..2) onDisk { folder, key, storage ->
            if (broken) File(folder, NAME).writeBytes(document(2, key, 11).copyOf(40))
            File(folder, "$NAME.bak").writeBytes(document(old, key, timeoutSeconds = 22))
            assertEquals(22, storage.start().settings?.timeoutSeconds, "broken $broken, backup v$old")
            assertEquals(listOf(NAME), folder.list()?.toList())
            assertFalse(folder.networkRemains(key))
        }
        // Nothing to go by: the owner is told, and nothing is thrown away.
        onDisk { folder, _, storage ->
            for (name in listOf(NAME, "$NAME.bak")) File(folder, name).writeBytes(ByteArray(100))
            assertTrue(storage.start().storageError)
            assertEquals(2, folder.list()?.size)
        }
    }

    @Test
    fun anEditIsSavedEvenIfAnOldFileCannotBeRemoved() = onDisk { folder, key, storage ->
        File(folder, NAME).writeBytes(document(2, key, 11))
        File(folder, "$NAME.bak").mkdir()
        val obstacle = File(folder, "$NAME.bak/old").apply { writeBytes(document(1, key, 22)) }
        val store = CallSettingsStore(storage, Dispatchers.IO) { true }
        val changed = configured.copy(timeoutSeconds = 7)
        assertEquals(CallSettingsStore.SaveResult.SAVED, store.save(store.state.first { it.loaded }.revision, changed))
        assertEquals(changed, store.settings.value, "Neither the SIP account nor the edit may be lost")
        assertTrue(store.state.value.migrationPending, "The owner is warned")
        assertFalse(store.state.value.storageError)
        assertEquals(changed, storage.start().settings)

        obstacle.delete()
        assertEquals(CallSettingsStore.SaveResult.SAVED, store.save(store.state.value.revision, changed.copy(timeoutSeconds = 8)))
        assertFalse(store.state.value.migrationPending)
        assertFalse(folder.networkRemains(key))
    }

    @Test
    fun anEditThatCannotBePreparedChangesNothing() {
        val draft = "$NAME.new"
        // Each returns what brings the disk back to normal.
        val obstacles = mapOf<String, (File) -> () -> Unit>(
            "cannot be created" to { folder ->
                File(folder, "$draft/old").run { parentFile!!.mkdir(); writeText("old") };
                { File(folder, draft).deleteRecursively() }
            },
            "cannot be created in a read-only folder" to { folder ->
                assertTrue(folder.setWritable(false));
                { folder.setWritable(true) }
            },
            "cannot be written" to { folder ->
                Files.createSymbolicLink(File(folder, draft).toPath(), File("/dev/full").toPath());
                { File(folder, draft).delete() }
            },
            "cannot be renamed" to { folder ->
                File(folder, draft).writeText("old")
                assertTrue(folder.setWritable(false));
                { folder.setWritable(true) }
            },
        )
        for ((name, obstruct) in obstacles) onDisk { folder, key, storage ->
            val main = File(folder, NAME).apply { writeBytes(document(2, key, 11)) }
            val before = main.readBytes()
            val store = CallSettingsStore(storage, Dispatchers.IO) { true }
            val opened = store.state.first { it.loaded }
            val changed = configured.copy(timeoutSeconds = 7)
            val clear = obstruct(folder)
            try {
                assertEquals(CallSettingsStore.SaveResult.NOT_SAVED, store.save(opened.revision, changed), name)
                assertContentEquals(before, main.readBytes(), name)
                assertEquals(11, CallSettingsDocument.open(main.readBytes(), key).settings.timeoutSeconds, name)
                assertEquals(11, store.settings.value?.timeoutSeconds, name)
                assertEquals(opened, store.state.value, name)
                assertEquals(11, storage.read()?.settings?.timeoutSeconds, "The key is still there: $name")
            } finally {
                clear()
            }
            assertEquals(CallSettingsStore.SaveResult.SAVED, store.save(opened.revision, changed), name)
            assertEquals(changed, storage.start().settings, name)
        }
    }

    @Test
    fun aBackupIsTheValidDocumentAfterAnInterruptedReplacement() = onDisk { folder, key, storage ->
        File(folder, NAME).writeBytes(byteArrayOf(1, 2, 3))
        File(folder, "$NAME.bak").writeBytes(CallSettingsDocument.seal(configured, key))
        assertEquals(configured, storage.start().settings)
        assertEquals(listOf(NAME), folder.list()?.toList())
    }

    @Test
    fun theFileIsReplacedAndClearedAsAWhole() = onDisk { folder, _, storage ->
        assertNull(storage.start().settings)
        File(folder, "$NAME.new").writeText("An interrupted first write")
        assertNull(storage.start().settings)
        assertEquals(emptyList(), folder.list()?.toList())

        val store = CallSettingsStore(storage, Dispatchers.IO) { true }
        assertEquals(CallSettingsStore.SaveResult.SAVED, store.save(store.state.first { it.loaded }.revision, configured))
        val changed = configured.copy(timeoutSeconds = 7)
        assertEquals(CallSettingsStore.SaveResult.SAVED, store.save(store.state.value.revision, changed))
        assertEquals(changed, storage.start().settings)
        assertEquals(listOf(NAME), folder.list()?.toList())

        File(folder, "$NAME.bak").writeText("old")
        store.reset()
        assertEquals(emptyList(), folder.list()?.toList())
        assertNull(storage.start().settings)
    }

    private companion object {
        const val NAME = "call-settings.bin"
    }

    private val configured = CallSettings(
        enabled = true,
        address = "12:34:56:78:9A:BC",
        sipPassword = "synthetic-test-password",
        accounts = listOf(SipAccount("alice", "Alice")),
    )
}
