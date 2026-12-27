package com.sbkubric.robby.applets.module

import com.sbkubric.robby.core.module.FirmwareBundle
import com.sbkubric.robby.core.module.FirmwareImage
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/** The files that a build carries for the module, made for the tests: this checkout has no real image. */
internal class FirmwareFiles(val version: String = "0.2.0-rc2", size: Int = 1_300) {
    val file: ByteArray = ByteArray(size) { if (it < 288) 0 else it.toByte() }.also { bytes ->
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).put(0, 0xe9.toByte()).putInt(32, 0xabcd5432.toInt())
        version.toByteArray().copyInto(bytes, 48)
        "robby_module".toByteArray().copyInto(bytes, 80)
    }
    val sha: String = MessageDigest.getInstance("SHA-256").digest(file).toHexString()
    val manifest: ByteArray =
        """{"schema":1,"target":"esp32","profile":"trace","version":"$version","size":$size,"sha256":"$sha"}""".toByteArray()
    val image: FirmwareImage get() = (FirmwareBundle.of(manifest, file) as FirmwareBundle.Ready).image

    /** The body of `fw_info` for a module that runs this image. */
    val info: ByteArray get() = byteArrayOf(0, version.length.toByte()) + ByteBuffer.allocate(4).putInt(file.size).array() +
        sha.hexToByteArray() + version.toByteArray()

    companion object {
        val compatibility: ByteArray = checkNotNull(FirmwareFiles::class.java.getResource("/module/compatibility.json")).readBytes()
    }
}
