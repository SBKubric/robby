package com.sbkubric.robby.core.module

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/** An image that may be offered to the module: its manifest, its descriptor and its bytes agree. */
class FirmwareImage internal constructor(val identity: FirmwareIdentity, private val bytes: ByteArray) {
    fun block(offset: Int): ByteArray = bytes.copyOfRange(offset, minOf(offset + FirmwareWire.BLOCK_BYTES, bytes.size))
}

/** The two files that a build may carry for the module: `firmware.json` and `robby_module.bin`. */
sealed interface FirmwareBundle {
    /** The build carries neither of them. */
    data object Absent : FirmwareBundle
    data object Broken : FirmwareBundle
    class Ready(val image: FirmwareImage) : FirmwareBundle

    companion object {
        const val MAX_MANIFEST_BYTES = 4_096
        const val MAX_IMAGE_BYTES = 0x1e0000

        // esp_image_header_t, esp_image_segment_header_t and esp_app_desc_t, little-endian.
        private const val IMAGE_MAGIC = 0xe9.toByte()
        private const val CHIP_AT = 12
        private const val CHIP_ESP32: Short = 0
        private const val DESCRIPTOR_AT = 24 + 8
        private const val DESCRIPTOR_MAGIC = 0xabcd5432.toInt()
        private const val VERSION_AT = DESCRIPTOR_AT + 16
        private const val PROJECT_AT = VERSION_AT + 32
        internal const val MIN_IMAGE_BYTES = DESCRIPTOR_AT + 256
        private const val PROJECT = "robby_module"
        private val SHA = Regex("[0-9a-f]{64}")

        /** [image] must not be changed afterwards. */
        fun of(manifest: ByteArray?, image: ByteArray?): FirmwareBundle {
            if (manifest == null && image == null) return Absent
            if (manifest == null || image == null || manifest.size > MAX_MANIFEST_BYTES) return Broken
            val identity = identity(manifest) ?: return Broken
            return if (describes(identity, image)) Ready(FirmwareImage(identity, image)) else Broken
        }

        private fun identity(manifest: ByteArray): FirmwareIdentity? {
            val fields = StrictJson.parse(manifest).fields("schema", "target", "profile", "version", "size", "sha256") ?: return null
            if (fields["schema"] != 1L || fields["target"] != "esp32" || fields["profile"] != "trace") return null
            val version = (fields["version"] as? String)?.let(FirmwareVersion::parse) ?: return null
            val size = fields["size"] as? Long ?: return null
            val sha = (fields["sha256"] as? String)?.takeIf(SHA::matches) ?: return null
            return FirmwareIdentity(version, size, sha).takeIf { it.possible }
        }

        private fun describes(identity: FirmwareIdentity, image: ByteArray): Boolean {
            if (image.size.toLong() != identity.size) return false
            val fields = ByteBuffer.wrap(image).order(ByteOrder.LITTLE_ENDIAN)
            return image[0] == IMAGE_MAGIC && fields.getShort(CHIP_AT) == CHIP_ESP32 && fields.getInt(DESCRIPTOR_AT) == DESCRIPTOR_MAGIC &&
                text(image, VERSION_AT) == identity.version.toString() && text(image, PROJECT_AT) == PROJECT &&
                MessageDigest.getInstance("SHA-256").digest(image).toHexString() == identity.sha256
        }

        /** Up to the NUL that ends it within its 32 bytes. */
        private fun text(image: ByteArray, from: Int): String? {
            val end = (from until from + 32).firstOrNull { image[it] == 0.toByte() } ?: return null
            return String(image, from, end - from, Charsets.ISO_8859_1)
        }
    }
}
