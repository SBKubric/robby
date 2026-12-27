package com.sbkubric.robby.applets.bridge

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import javax.crypto.SecretKey

/**
 * One sealed document. Earlier versions wrote it with Android's `AtomicFile`: the names of the temporary and the backup
 * file are the same. Those files may hold secrets that the document no longer has, so they are removed at every chance,
 * and whoever reads or writes learns whether any is left. Calls must not overlap.
 */
internal class CallSettingsFile(private val file: File, private val keys: Keys) : CallSettingsStore.Storage {
    interface Keys {
        fun find(): SecretKey?
        fun create(): SecretKey
        fun delete()
    }

    private val unfinished = File(file.path + ".new")
    private val backup = File(file.path + ".bak")

    override fun read(): CallSettingsStore.Stored? {
        val key = keys.find()
        val current = open(file, key)
        if (current != null) {
            val clean = cleaned()
            return CallSettingsStore.Stored(current.settings, outdated = current.outdated || !clean)
        }
        // Only without a readable document does a backup mean that a replacement was interrupted.
        val previous = open(backup, key)
        if (previous == null) {
            check(!file.exists() && !backup.exists())
            unfinished.delete()
            return null
        }
        val restored = runCatching { move(backup) }.isSuccess
        // If it could not be moved, it is still the only good document: write() will remove it.
        val clean = restored && cleaned()
        return CallSettingsStore.Stored(previous.settings, outdated = previous.outdated || !clean)
    }

    /** Null if there is no such file or it is not a whole document of ours. */
    private fun open(document: File, key: SecretKey?): CallSettingsStore.Stored? {
        if (key == null || !document.isFile || document.length() > CallSettingsDocument.MAX_DOCUMENT_BYTES) return null
        return runCatching { CallSettingsDocument.open(document.readBytes(), key) }.getOrNull()
    }

    override fun write(settings: CallSettings): Boolean {
        val document = try {
            CallSettingsDocument.seal(settings, keys.find() ?: keys.create()).also(::replace)
        } catch (e: Exception) {
            unfinished.delete()
            throw CallSettingsStore.NotSaved(e)
        }
        check(file.readBytes().contentEquals(document))
        return cleaned()
    }

    /** The last step is the only one that touches the document, and it is atomic. */
    private fun replace(document: ByteArray) {
        FileOutputStream(unfinished).use {
            it.write(document)
            it.fd.sync()
        }
        move(unfinished)
    }

    override fun clear() {
        try {
            keys.delete()
        } finally {
            val all = listOf(file, unfinished, backup)
            all.forEach { it.delete() }
            check(all.none { it.exists() })
        }
    }

    private fun cleaned(): Boolean = listOf(unfinished, backup).onEach { it.delete() }.none { it.exists() }

    private fun move(from: File) {
        Files.move(from.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }
}
