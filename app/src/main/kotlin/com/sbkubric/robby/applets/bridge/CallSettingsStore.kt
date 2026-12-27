package com.sbkubric.robby.applets.bridge

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.PowerManager
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.sbkubric.robby.core.bridge.SipAccount
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.security.KeyStore
import java.util.Collections
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class CallSettingsStore internal constructor(
    private val storage: Storage,
    private val io: CoroutineDispatcher,
    private val awakeAllowed: () -> Boolean = { true },
    private val moduleAvailable: (String) -> Boolean,
) {
    constructor(context: Context) : this(
        CallSettingsFile(File(context.applicationContext.noBackupFilesDir, "call-settings.bin"), AndroidKeys),
        Dispatchers.IO,
        ModuleAccess(context.applicationContext)::awakeAllowed,
        ModuleAccess(context.applicationContext)::isBonded,
    )

    private val lock = Mutex()
    private val current = MutableStateFlow<CallSettings?>(null)
    val settings: StateFlow<CallSettings?> = current.asStateFlow()

    private val snapshot = MutableStateFlow(Snapshot())
    internal val state: StateFlow<Snapshot> = snapshot.asStateFlow()

    init {
        CoroutineScope(io).launch { lock.withLock { loadIfNeeded() } }
    }

    internal suspend fun save(expectedRevision: Long, update: CallSettings): SaveResult = withContext(io) {
        lock.withLock {
            loadIfNeeded()
            if (snapshot.value.revision != expectedRevision) return@withLock SaveResult.STALE
            val value = update.immutableCopy()
            if (value.validationError() != null) return@withLock SaveResult.INVALID
            val selectingModule = value.address.isNotEmpty() && value.address != snapshot.value.settings?.address
            val needsBond = value.enabled || selectingModule
            if (needsBond && !moduleAvailable(value.address)) return@withLock SaveResult.MODULE_UNAVAILABLE
            if (value.enabled && !awakeAllowed()) return@withLock SaveResult.BATTERY_RESTRICTED
            if (value == snapshot.value.settings) {
                if (snapshot.value.migrationPending && replaced(value)) publish(value)
                return@withLock SaveResult.SAVED
            }
            // The old configuration stays in force until the new one is on the disk: a failed save must not stop the bridge.
            try {
                var clean = storage.write(value)
                val stillBonded = !needsBond || moduleAvailable(value.address)
                if (!stillBonded || (value.enabled && !awakeAllowed())) {
                    val disabled = value.copy(enabled = false, address = if (stillBonded) value.address else "")
                    val saved = try {
                        clean = storage.write(disabled)
                        disabled
                    } catch (_: NotSaved) {
                        value // The state is what the disk holds, as if the restriction had come later.
                    }
                    publish(saved, migrationPending = !clean)
                    return@withLock if (stillBonded) SaveResult.BATTERY_RESTRICTED else SaveResult.MODULE_UNAVAILABLE
                }
                publish(value, migrationPending = !clean)
                SaveResult.SAVED
            } catch (_: NotSaved) {
                SaveResult.NOT_SAVED
            } catch (_: Exception) {
                // Nobody knows what a restart would find: it must not silently bring back an active configuration.
                // The backend attempts both key removal and file removal independently.
                try { storage.clear() } catch (_: Exception) { /* Remain disabled and report a storage fault. */ }
                publish(null, storageError = true)
                SaveResult.STORAGE_ERROR
            }
        }
    }

    /** Stops use of the configuration even when its physical removal fails. */
    suspend fun reset() = withContext(io) {
        lock.withLock {
            current.value = null
            try {
                storage.clear()
                publish(null)
            } catch (_: Exception) {
                publish(null, storageError = true)
                throw IOException("Could not clear call settings")
            }
        }
    }

    private fun loadIfNeeded() {
        if (snapshot.value.loaded) return
        try {
            val stored = storage.read()
            val loaded = stored?.settings?.immutableCopy()
            check(loaded?.validationError() == null)
            // An old document still holds the password of the owner's Wi-Fi. If it cannot be replaced now, the settings are
            // good all the same: the owner sees the state, and the next start or save tries again.
            publish(loaded, migrationPending = loaded != null && stored.outdated && !replaced(loaded))
        } catch (_: Exception) {
            publish(null, storageError = true)
        }
    }

    private fun replaced(settings: CallSettings): Boolean = try {
        storage.write(settings)
    } catch (_: Exception) {
        false
    }

    private fun publish(value: CallSettings?, storageError: Boolean = false, migrationPending: Boolean = false) {
        current.value = value
        snapshot.value = Snapshot(value, snapshot.value.revision + 1, loaded = true, storageError, migrationPending)
    }

    private fun CallSettings.immutableCopy(): CallSettings = copy(accounts = Collections.unmodifiableList(accounts.toList()))

    internal data class Snapshot(
        val settings: CallSettings? = null,
        val revision: Long = 0,
        val loaded: Boolean = false,
        val storageError: Boolean = false,
        /** The disk may still hold a document of the previous version, with the password of the owner's Wi-Fi. */
        val migrationPending: Boolean = false,
    )

    internal enum class SaveResult { SAVED, INVALID, STALE, MODULE_UNAVAILABLE, BATTERY_RESTRICTED, NOT_SAVED, STORAGE_ERROR }

    /** [outdated]: written by a previous version and due to be replaced. */
    internal class Stored(val settings: CallSettings, val outdated: Boolean)

    /** Nothing has changed: the previous document, if there was one, is still good. */
    internal class NotSaved(cause: Throwable) : IOException(cause)

    internal interface Storage {
        fun read(): Stored?
        /**
         * Throws [NotSaved], or any other exception if the previous document may be lost as well. False: saved, but a file
         * of a previous version could not be removed.
         */
        fun write(settings: CallSettings): Boolean
        fun clear()
    }
}

/** Queries only devices the user has already paired in Android. Never starts discovery. */
internal class ModuleAccess(private val context: Context) {
    data class Device(val address: String, val name: String?)

    fun bluetoothGranted(): Boolean =
        context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    /** Without the exemption Doze ignores the wake lock that keeps the module's channel alive. */
    fun awakeAllowed(): Boolean = context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)

    fun isBonded(address: String): Boolean = pairedDevices().any { it.address == address }

    suspend fun devices(): List<Device> = withContext(Dispatchers.IO) { pairedDevices() }

    @SuppressLint("MissingPermission") // A permission change between check and query returns no devices.
    private fun pairedDevices(): List<Device> {
        if (!bluetoothGranted()) return emptyList()
        return try {
            val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            if (adapter?.isEnabled != true) emptyList() else adapter.bondedDevices
                .map { Device(it.address, it.name?.takeIf(String::isNotBlank)) }
                .sortedWith(compareBy({ it.name }, { it.address }))
        } catch (_: SecurityException) {
            emptyList()
        }
    }
}

private object AndroidKeys : CallSettingsFile.Keys {
    private const val PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "robby.call-settings.v1"

    override fun find(): SecretKey? = keystore().getKey(KEY_ALIAS, null) as? SecretKey

    override fun delete() = keystore().deleteEntry(KEY_ALIAS)

    override fun create(): SecretKey = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).run {
        init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build(),
        )
        generateKey()
    }

    private fun keystore() = KeyStore.getInstance(PROVIDER).apply { load(null) }
}

internal object CallSettingsDocument {
    const val MAX_DOCUMENT_BYTES = 64 * 1024
    private const val NONCE_BYTES = 12
    private const val TAG_BITS = 128
    private const val VERSION: Byte = 2
    /** Had the name and password of a Wi-Fi network after the address. */
    private const val VERSION_WITH_WIFI: Byte = 1
    private const val HEADER_BYTES = 4

    private fun header(version: Byte) = byteArrayOf('R'.code.toByte(), 'C'.code.toByte(), 'S'.code.toByte(), version)

    fun seal(settings: CallSettings, key: SecretKey): ByteArray = object : ByteArrayOutputStream(MAX_DOCUMENT_BYTES) {
        fun encrypt(): ByteArray = try {
            check(settings.validationError() == null)
            DataOutputStream(this).use { output ->
                output.writeBoolean(settings.enabled)
                output.writeUTF(settings.address)
                output.writeUTF(settings.sipPassword)
                output.writeInt(settings.timeoutSeconds)
                output.writeInt(settings.accounts.size)
                settings.accounts.forEach {
                    output.writeUTF(it.login)
                    output.writeUTF(it.name)
                }
            }
            val header = header(VERSION)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            check(cipher.iv.size == NONCE_BYTES)
            cipher.updateAAD(header)
            header + cipher.iv + cipher.doFinal(buf, 0, count)
        } finally {
            buf.fill(0)
        }
    }.encrypt()

    fun open(document: ByteArray, key: SecretKey): CallSettingsStore.Stored {
        val payloadOffset = HEADER_BYTES + NONCE_BYTES
        check(document.size in (payloadOffset + TAG_BITS / 8)..MAX_DOCUMENT_BYTES)
        val version = document[HEADER_BYTES - 1]
        val header = header(version)
        check((version == VERSION || version == VERSION_WITH_WIFI) && document.copyOf(HEADER_BYTES).contentEquals(header))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, document, HEADER_BYTES, NONCE_BYTES))
        cipher.updateAAD(header)
        val plaintext = cipher.doFinal(document, payloadOffset, document.size - payloadOffset)
        return try {
            DataInputStream(ByteArrayInputStream(plaintext)).use { input ->
                val enabled = input.readBoolean()
                val address = input.readUTF()
                if (version == VERSION_WITH_WIFI) repeat(2) { input.readUTF() }
                val sipPassword = input.readUTF()
                val timeout = input.readInt()
                val count = input.readInt()
                check(count in 0..CallSettings.MAX_ACCOUNTS)
                val accounts = List(count) { SipAccount(login = input.readUTF(), name = input.readUTF()) }
                check(input.read() == -1)
                val settings = CallSettings(enabled, address, sipPassword, accounts, timeout)
                check(settings.validationError() == null)
                CallSettingsStore.Stored(settings, outdated = version != VERSION)
            }
        } finally {
            plaintext.fill(0)
        }
    }
}
