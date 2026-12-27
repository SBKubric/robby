package com.sbkubric.robby.core.module

import java.nio.ByteBuffer

/** What an image is, for both sides. [sha256] of the whole file, in lower-case hex, alone tells two images apart. */
data class FirmwareIdentity(val version: FirmwareVersion, val size: Long, val sha256: String) {
    /** The triple 0.0.0 stands for a module that has not named its firmware, so no image has it. */
    val possible: Boolean get() = size in FirmwareBundle.MIN_IMAGE_BYTES..FirmwareBundle.MAX_IMAGE_BYTES &&
        version.toString().substringBefore('-') != FirmwareVersion.UNKNOWN.toString()
}

enum class FirmwareRefusal(val code: Int) {
    CALL_BUSY(0x01), UPDATE_BUSY(0x02), SIZE(0x03), IMAGE(0x04), ORDER(0x05), WRITE(0x06), SHA(0x07), BOOT_SELECT(0x08), TIMEOUT(0x0a),
}

/** The module's `fw_status`. [refusal] is there exactly when [phase] is [Phase.REFUSED]; [next] is then zero. */
data class FirmwareStatus(val id: Long, val phase: Phase, val refusal: FirmwareRefusal?, val next: Long) {
    enum class Phase(val code: Int) { READY(0x01), WRITTEN(0x02), SWITCHING(0x03), REFUSED(0x7f) }
}

/** The bodies of the `fw_*` records. */
object FirmwareWire {
    const val BLOCK_BYTES = 512
    private const val SHA_BYTES = 32
    private const val INFO_HEADER_BYTES = 38
    private const val VALID = 0

    fun begin(id: Long, image: FirmwareIdentity): ByteArray {
        val version = image.version.toString().toByteArray(Charsets.US_ASCII)
        return ByteBuffer.allocate(8 + SHA_BYTES + 1 + version.size)
            .putInt(id.toInt()).putInt(image.size.toInt()).put(image.sha256.hexToByteArray()).put(version.size.toByte()).put(version).array()
    }

    fun data(id: Long, offset: Long, bytes: ByteArray): ByteArray {
        require(bytes.size in 1..BLOCK_BYTES)
        return ByteBuffer.allocate(8 + bytes.size).putInt(id.toInt()).putInt(offset.toInt()).put(bytes).array()
    }

    fun end(id: Long): ByteArray = ByteBuffer.allocate(4).putInt(id.toInt()).array()

    /** Throws [ModuleWireException] if the module says anything but a valid running image. */
    fun info(body: ByteArray): FirmwareIdentity {
        if (body.size <= INFO_HEADER_BYTES || body[0].toInt() != VALID || body[1].toInt() != body.size - INFO_HEADER_BYTES) WireText.badFormat()
        val fields = ByteBuffer.wrap(body, 2, 4)
        val version = FirmwareVersion.parse(String(body, INFO_HEADER_BYTES, body.size - INFO_HEADER_BYTES, Charsets.ISO_8859_1)) ?: WireText.badFormat()
        return FirmwareIdentity(version, fields.u32(), body.copyOfRange(6, INFO_HEADER_BYTES).toHexString())
    }

    /** Throws [ModuleWireException] for a combination that the protocol does not know. */
    fun status(body: ByteArray): FirmwareStatus {
        if (body.size != 10) WireText.badFormat()
        val fields = ByteBuffer.wrap(body)
        val id = fields.u32()
        val phaseCode = fields.get().toInt() and 0xff
        val code = fields.get().toInt() and 0xff
        val next = fields.u32()
        val phase = FirmwareStatus.Phase.entries.firstOrNull { it.code == phaseCode } ?: WireText.badFormat()
        val refusal = FirmwareRefusal.entries.firstOrNull { it.code == code }
        val valid = when (phase) {
            FirmwareStatus.Phase.READY -> code == 0 && next == 0L
            FirmwareStatus.Phase.WRITTEN, FirmwareStatus.Phase.SWITCHING -> code == 0
            FirmwareStatus.Phase.REFUSED -> refusal != null && next == 0L
        }
        if (id == 0L || !valid) WireText.badFormat()
        return FirmwareStatus(id, phase, refusal, next)
    }

    private fun ByteBuffer.u32(): Long = int.toLong() and 0xffff_ffffL
}
