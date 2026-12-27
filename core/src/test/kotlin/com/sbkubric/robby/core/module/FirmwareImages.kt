package com.sbkubric.robby.core.module

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/** An ESP32 application as far as the phone looks into it: headers, descriptor and any bytes after them. */
fun firmwareFile(version: String = "0.2.0-rc1", size: Int = 1_300, project: String = "robby_module", fill: Int = 0): ByteArray {
    val bytes = ByteArray(size) { if (it < 288) 0 else (it + fill).toByte() }
    ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).put(0, 0xe9.toByte()).put(1, 1).putInt(32, 0xabcd5432.toInt())
    version.toByteArray().copyInto(bytes, 48)
    project.toByteArray().copyInto(bytes, 80)
    return bytes
}

fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()

fun manifest(file: ByteArray, version: String = "0.2.0-rc1", size: Any = file.size, sha: String = sha256(file)): String =
    """{"schema":1,"target":"esp32","profile":"trace","version":"$version","size":$size,"sha256":"$sha"}"""

fun firmwareImage(version: String = "0.2.0-rc1", size: Int = 1_300, fill: Int = 0): FirmwareImage {
    val file = firmwareFile(version, size, fill = fill)
    return (FirmwareBundle.of(manifest(file, version).toByteArray(), file) as FirmwareBundle.Ready).image
}
