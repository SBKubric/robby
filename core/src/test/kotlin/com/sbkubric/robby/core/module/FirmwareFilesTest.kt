package com.sbkubric.robby.core.module

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class FirmwareFilesTest {
    private fun version(text: String) = assertNotNull(FirmwareVersion.parse(text), text)

    @Test
    fun `only canonical versions are versions`() {
        for (text in listOf("0.0.0", "0.2.0-rc1", "0.2.0-rc98", "9999.99.99", "10.0.7")) assertEquals(text, version(text).toString())
        val bad = listOf(
            "", "v0.2.0", "0.2", "0.2.0.1", "00.2.0", "0.02.0", "0.2.00", "10000.0.0", "0.100.0", "0.0.100", "0.2.0-rc0", "0.2.0-rc99",
            "0.2.0-rc01", "0.2.0-RC1", "0.2.0-rc", "0.2.0-beta1", " 0.2.0", "0.2.0\n", "0.2.0\u0000", "\u0660.2.0",
        )
        for (text in bad) assertNull(FirmwareVersion.parse(text), text)
    }

    @Test
    fun `versions are ordered by the triple, then by the candidate, and the release comes last`() {
        val ascending = listOf(
            "0.0.0", "0.1.99", "0.2.0-rc1", "0.2.0-rc2", "0.2.0-rc10", "0.2.0-rc98", "0.2.0", "0.2.1-rc1", "0.10.0", "1.0.0-rc1", "1.0.0", "10.0.0",
        )
        assertEquals(ascending, ascending.reversed().map(::version).sorted().map { it.toString() })
    }

    @Test
    fun `an image is ready only when its manifest, descriptor and bytes agree`() {
        val file = firmwareFile(size = 1_300)
        val image = assertIs<FirmwareBundle.Ready>(FirmwareBundle.of(manifest(file).toByteArray(), file)).image
        assertEquals(FirmwareIdentity(version("0.2.0-rc1"), 1_300, sha256(file)), image.identity)
        assertEquals(listOf(512, 512, 276), listOf(0, 512, 1_024).map { image.block(it).size })
        assertContentEquals(file, image.block(0) + image.block(512) + image.block(1_024))
        val smallest = firmwareFile("1.0.0", 288)
        assertIs<FirmwareBundle.Ready>(FirmwareBundle.of(manifest(smallest, "1.0.0").toByteArray(), smallest))
        val largest = firmwareFile(size = 0x1e0000)
        assertIs<FirmwareBundle.Ready>(FirmwareBundle.of(manifest(largest).toByteArray(), largest))
        val spaced = "\n " + manifest(file).replace(":", " : ") + "\n"
        assertIs<FirmwareBundle.Ready>(FirmwareBundle.of(spaced.toByteArray(), file))
    }

    @Test
    fun `a build without both files is no error and a build with one of them is`() {
        val file = firmwareFile()
        assertEquals(FirmwareBundle.Absent, FirmwareBundle.of(null, null))
        assertEquals(FirmwareBundle.Broken, FirmwareBundle.of(null, file))
        assertEquals(FirmwareBundle.Broken, FirmwareBundle.of(manifest(file).toByteArray(), null))
    }

    @Test
    fun `anything wrong with the manifest makes the image useless`() {
        val file = firmwareFile()
        val good = manifest(file)
        val cases = mapOf(
            "a wrong sum" to manifest(file, sha = "0".repeat(64)), "an upper-case sum" to manifest(file, sha = sha256(file).uppercase()),
            "a wrong size" to manifest(file, size = file.size + 1), "a size in quotes" to manifest(file, size = "\"${file.size}\""),
            "a size with a point" to manifest(file, size = "${file.size}.0"), "a size with a zero" to manifest(file, size = "0${file.size}"),
            "another schema" to good.replace("\"schema\":1", "\"schema\":2"), "a schema in quotes" to good.replace("\"schema\":1", "\"schema\":\"1\""),
            "another chip" to good.replace("esp32", "esp32s3"), "another profile" to good.replace("trace", "release"),
            "a missing key" to good.replace("\"profile\":\"trace\",", ""), "one key more" to good.replace("{", "{\"note\":\"\","),
            "a repeated key" to good.replace("{", "{\"schema\":1,"), "an array" to "[$good]", "a tail of text" to "$good{}",
            "a BOM" to "\uFEFF$good", "a cut text" to good.dropLast(1), "nothing" to "",
        )
        for ((case, text) in cases) assertEquals(FirmwareBundle.Broken, FirmwareBundle.of(text.toByteArray(), file), case)
        val notText = good.toByteArray().also { it[good.indexOf("trace")] = 0xff.toByte() }
        assertEquals(FirmwareBundle.Broken, FirmwareBundle.of(notText, file))
    }

    @Test
    fun `anything wrong with the file makes it useless even if its own sum is right`() {
        val file = firmwareFile()
        fun changed(index: Int) = file.copyOf().also { it[index] = (it[index] + 1).toByte() }
        for ((case, other) in mapOf("shorter" to file.copyOf(file.size - 1), "with a tail" to file.copyOf(file.size + 1), "damaged" to changed(700))) {
            assertEquals(FirmwareBundle.Broken, FirmwareBundle.of(manifest(file).toByteArray(), other), case)
        }
        val cases = mapOf(
            "no magic" to (changed(0) to "0.2.0-rc1"), "another chip" to (changed(12) to "0.2.0-rc1"), "no descriptor" to (changed(32) to "0.2.0-rc1"),
            "another project" to (firmwareFile(project = "robby_modulo") to "0.2.0-rc1"),
            "a longer project" to (firmwareFile(project = "robby_module2") to "0.2.0-rc1"),
            "another version" to (firmwareFile("0.2.0") to "0.2.0-rc1"), "not a version" to (firmwareFile("0.2") to "0.2"),
            "the reserved version" to (firmwareFile("0.0.0") to "0.0.0"), "a candidate of it" to (firmwareFile("0.0.0-rc1") to "0.0.0-rc1"),
            "too small" to (file.copyOf(287) to "0.2.0-rc1"), "too large" to (firmwareFile(size = 0x1e0001) to "0.2.0-rc1"),
        )
        for ((case, value) in cases) {
            assertEquals(FirmwareBundle.Broken, FirmwareBundle.of(manifest(value.first, value.second).toByteArray(), value.first), case)
        }
    }

    // --- Compatibility -----------------------------------------------------------------------------------------------

    private val table = checkNotNull(javaClass.getResource("/module/compatibility.json")).readText()

    @Test
    fun `the table keeps its features in order`() {
        val features = assertNotNull(ModuleCompatibility.parse(table.toByteArray())).features
        assertEquals(listOf("incoming_bridge", "firmware_update"), features.map { it.id })
        assertEquals(listOf("Мост входящих звонков", "Обновление прошивки из Robby"), features.map { it.nameRu })
        assertEquals(listOf("0.0.0", "0.2.0-rc1"), features.map { it.minFirmware.toString() })
    }

    @Test
    fun `a feature needs at least its firmware, and a module without a number counts as the lowest`() {
        val compatibility = ModuleCompatibility.parse(table.toByteArray())
        val tooOld = "Недоступно: нужна прошивка модуля не ниже 0.2.0-rc1."
        for (known in listOf(null, "0.0.0", "0.1.99")) {
            val version = known?.let(::version)
            assertNull(compatibility.refusal(ModuleCompatibility.INCOMING_BRIDGE, version))
            assertEquals(tooOld, compatibility.refusal(ModuleCompatibility.FIRMWARE_UPDATE, version))
        }
        for (known in listOf("0.2.0-rc1", "0.2.0", "1.0.0")) {
            assertNull(compatibility.refusal(ModuleCompatibility.FIRMWARE_UPDATE, version(known)))
        }
        val raised = ModuleCompatibility.parse(table.replace("0.0.0", "0.3.0").toByteArray())
        assertEquals("Недоступно: нужна прошивка модуля не ниже 0.3.0.", raised.refusal(ModuleCompatibility.INCOMING_BRIDGE, null))
    }

    @Test
    fun `a table that cannot be trusted allows nothing`() {
        val minimum = "\"minFirmware\": \"0.0.0\""
        val bad = mapOf(
            "another schema" to table.replace("\"schema\": 1", "\"schema\": 2"), "a version with v" to table.replace("0.2.0-rc1", "v0.2.0-rc1"),
            "a repeated id" to table.replace("firmware_update", "incoming_bridge"),
            "a repeated key" to table.replace("\"schema\": 1", "\"schema\": 1, \"schema\": 1"),
            "a repeated key of a feature" to table.replace(minimum, "$minimum, $minimum"),
            "one key more" to table.replace(minimum, "$minimum, \"note\": \"\""), "a missing name" to table.replace("\"nameRu\": \"Мост входящих звонков\", ", ""),
            "an empty name" to table.replace("Мост входящих звонков", ""), "a cut table" to table.trim().dropLast(1), "nothing" to "",
            "features of another kind" to """{"schema":1,"features":{}}""", "a feature of another kind" to """{"schema":1,"features":["incoming_bridge"]}""",
        )
        for ((case, text) in bad) assertNull(ModuleCompatibility.parse(text.toByteArray()), case)
        assertNull(ModuleCompatibility.parse(null))
        val unreadable: ModuleCompatibility? = null
        val reason = "Недоступно: не удалось прочитать таблицу совместимости модуля."
        for (feature in listOf(ModuleCompatibility.INCOMING_BRIDGE, ModuleCompatibility.FIRMWARE_UPDATE)) {
            assertEquals(reason, unreadable.refusal(feature, version("9.0.0")))
        }
        assertEquals(reason, ModuleCompatibility.parse(table.toByteArray()).refusal("unlisted", version("9.0.0")))
    }
}
