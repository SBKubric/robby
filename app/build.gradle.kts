import com.android.build.api.variant.HostTestBuilder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CharacterCodingException
import java.security.MessageDigest

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

/**
 * The JSON that Robby accepts, by the same rules as StrictJson in :core: objects, arrays, strings and whole numbers, no
 * repeated keys. Whatever is packed must be readable by the app, so change both together.
 */
class StrictJson private constructor(private val text: String) {
    private var at = 0

    private fun value(): Any {
        space()
        return when (peek()) {
            '{' -> {
                val members = LinkedHashMap<String, Any>()
                list('}') {
                    space()
                    val key = string()
                    space()
                    take(':')
                    if (members.put(key, value()) != null) malformed("repeated key \"$key\"")
                }
                members
            }
            '[' -> ArrayList<Any>().also { items -> list(']') { items += value() } }
            '"' -> string()
            else -> {
                val digits = NUMBER.matchAt(text, at)?.value ?: malformed("unexpected text")
                at += digits.length
                digits.toLongOrNull() ?: malformed("number out of range")
            }
        }
    }

    private fun list(end: Char, item: () -> Unit) {
        at++
        space()
        if (peek() != end) {
            item()
            space()
            while (peek() != end) {
                take(',')
                item()
                space()
            }
        }
        at++
    }

    private fun string(): String {
        take('"')
        val result = StringBuilder()
        while (true) {
            when (val next = peek().also { at++ }) {
                '"' -> return result.toString()
                '\\' -> result.append(escaped())
                else -> if (next < ' ') malformed("control character in a string") else result.append(next)
            }
        }
    }

    private fun escaped(): Char = when (val kind = peek().also { at++ }) {
        '"', '\\', '/' -> kind
        'b' -> '\b'
        'f' -> '\u000c'
        'n' -> '\n'
        'r' -> '\r'
        't' -> '\t'
        'u' -> {
            val digits = text.substring(at, minOf(at + 4, text.length))
            if (!HEX.matches(digits)) malformed("bad escape")
            at += 4
            digits.toInt(16).toChar()
        }
        else -> malformed("bad escape")
    }

    private fun peek(): Char = if (at < text.length) text[at] else malformed("unexpected end")

    private fun take(expected: Char) {
        if (peek() != expected) malformed("expected '$expected'")
        at++
    }

    private fun space() {
        while (at < text.length && text[at] in " \t\r\n") at++
    }

    private fun malformed(why: String): Nothing = throw GradleException("$why at character $at")

    companion object {
        private val HEX = Regex("[0-9a-fA-F]{4}")
        private val NUMBER = Regex("-?(0|[1-9][0-9]*)")

        /** Map, List, String or Long. */
        fun parse(bytes: ByteArray, name: String): Any = try {
            StrictJson(Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()).run {
                value().also {
                    space()
                    if (at != text.length) malformed("text after the end")
                }
            }
        } catch (e: CharacterCodingException) {
            throw GradleException("$name is not UTF-8", e)
        } catch (e: GradleException) {
            throw GradleException("$name is not the JSON that Robby reads: ${e.message}", e)
        }

        fun fields(value: Any?, name: String, vararg keys: String): Map<*, *> =
            (value as? Map<*, *>)?.takeIf { it.keys == keys.toSet() }
                ?: throw GradleException("$name must be an object with exactly the keys ${keys.joinToString()}")
    }
}

/** Puts config/module-compatibility.json into the APK as assets/module/compatibility.json, byte for byte. */
abstract class ModuleCompatibilityAsset : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val source: RegularFileProperty

    @get:OutputDirectory
    abstract val output: DirectoryProperty

    @TaskAction
    fun copy() {
        val file = source.get().asFile
        val name = file.name
        verify(file.length() <= MAX_SIZE) { "$name has ${file.length()} bytes, allowed $MAX_SIZE" }
        val bytes = file.readBytes()
        val table = StrictJson.fields(StrictJson.parse(bytes, name), name, "schema", "features")
        verify(table["schema"] == 1L) { "$name has an unknown schema" }
        val rows = table["features"] as? List<*> ?: throw GradleException("$name: features must be a list")
        val ids = rows.map { row ->
            val fields = StrictJson.fields(row, "A feature in $name", "id", "nameRu", "minFirmware")
            for (key in listOf("id", "nameRu")) verify((fields[key] as? String)?.isNotBlank() == true) { "$name has a feature without $key" }
            val version = fields["minFirmware"]
            verify(version is String && ModuleFirmwareAssets.VERSION.matches(version)) { "$name has a bad version: $version" }
            fields["id"]
        }
        verify(ids.toSet().size == ids.size) { "$name has a repeated id" }
        output.file("module/compatibility.json").get().asFile.apply { parentFile.mkdirs() }.writeBytes(bytes)
    }

    private fun verify(condition: Boolean, message: () -> String) {
        if (!condition) throw GradleException("Module compatibility: ${message()}")
    }

    private companion object {
        const val MAX_SIZE = 65_536L
    }
}

/**
 * Checks the firmware prepared by tools/release-module and puts it into the APK under assets/module. The rules are those of
 * FirmwareBundle in :core: the app ignores a firmware that breaks any of them.
 */
abstract class ModuleFirmwareAssets : DefaultTask() {
    @get:InputFiles
    @get:Optional
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val source: DirectoryProperty

    @get:OutputDirectory
    abstract val output: DirectoryProperty

    @TaskAction
    fun copy() {
        val directory = source.orNull?.asFile ?: throw GradleException(
            "This build type needs the module firmware: pass -Probby.moduleFirmwareDir=<directory with " +
                "$IMAGE and $MANIFEST> (see docs/release.md)",
        )
        val names = directory.list().orEmpty().toSet()
        verify(names == setOf(IMAGE, MANIFEST)) { "expected exactly $IMAGE and $MANIFEST in $directory, found $names" }
        fun read(name: String, sizes: LongRange): ByteArray {
            val file = directory.resolve(name)
            verify(file.length() in sizes) { "$name has ${file.length()} bytes, allowed $sizes" }
            return file.readBytes()
        }
        val manifest = read(MANIFEST, 1L..MAX_MANIFEST_SIZE)
        val image = read(IMAGE, MIN_SIZE..MAX_SIZE)

        val fields = StrictJson.fields(
            StrictJson.parse(manifest, MANIFEST), MANIFEST, "schema", "target", "profile", "version", "size", "sha256",
        )
        val version = fields["version"]
        verify(version is String && VERSION.matches(version)) { "$MANIFEST has a bad version: $version" }
        verify(version.toString().substringBefore('-') != "0.0.0") { "version $version is reserved for firmware without a number" }
        val sha256 = MessageDigest.getInstance("SHA-256").digest(image).joinToString("") { "%02x".format(it) }
        val expected = mapOf(
            "schema" to 1L, "target" to "esp32", "profile" to "trace", "version" to version, "size" to image.size.toLong(),
            "sha256" to sha256,
        )
        verify(fields == expected) { "$MANIFEST does not describe $IMAGE: found $fields, expected $expected" }

        // The application descriptor follows the 24-byte image header and the 8-byte segment header.
        val header = ByteBuffer.wrap(image).order(ByteOrder.LITTLE_ENDIAN)
        verify(image[0] == 0xe9.toByte() && header.getShort(12) == 0.toShort()) { "$IMAGE is not an ESP32 image" }
        verify(header.getInt(32) == 0xabcd5432.toInt()) { "$IMAGE has no application descriptor" }
        val described = text(image, 48) to text(image, 80)
        verify(described == (version to "robby_module")) { "$IMAGE describes itself as $described, expected $version" }

        val target = output.dir("module").get().asFile.apply { mkdirs() }
        target.resolve(IMAGE).writeBytes(image)
        target.resolve(MANIFEST).writeBytes(manifest)
    }

    /** Null without the NUL that must end it within its 32 bytes. */
    private fun text(image: ByteArray, from: Int): String? =
        String(image, from, 32, Charsets.ISO_8859_1).takeIf { '\u0000' in it }?.substringBefore('\u0000')

    private fun verify(condition: Boolean, message: () -> String) {
        if (!condition) throw GradleException("Module firmware: ${message()}")
    }

    companion object {
        private const val IMAGE = "robby_module.bin"
        private const val MANIFEST = "firmware.json"
        private const val MAX_MANIFEST_SIZE = 4_096L
        private const val MIN_SIZE = 288L
        private const val MAX_SIZE = 0x1e0000L

        /** FirmwareVersion in :core. */
        val VERSION = Regex("""(0|[1-9][0-9]{0,3})(\.(0|[1-9][0-9]?)){2}(-rc([1-9]|[1-8][0-9]|9[0-8]))?""")
    }
}

// Release signing comes from the environment (GitHub Secrets in release.yml).
// Without it the release build stays unsigned, so local and debug builds need no secrets.
val releaseKeystoreFile: String? = System.getenv("ROBBY_KEYSTORE_FILE")
val releaseKeystorePassword: String? = System.getenv("ROBBY_KEYSTORE_PASSWORD")
val releaseKeyAlias: String? = System.getenv("ROBBY_KEY_ALIAS")
val releaseKeyPassword: String? = System.getenv("ROBBY_KEY_PASSWORD")
val hasReleaseSigning = listOf(
    releaseKeystoreFile, releaseKeystorePassword, releaseKeyAlias, releaseKeyPassword,
).all { !it.isNullOrEmpty() }

android {
    namespace = "com.sbkubric.robby"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.sbkubric.robby"
        minSdk = 31
        targetSdk = 37
        // release.yml passes both from the tag vX.Y.Z or vX.Y.Z-rcN.
        versionCode = providers.gradleProperty("robby.versionCode").getOrElse("1").toInt()
        versionName = providers.gradleProperty("robby.versionName").getOrElse("0.0.0-dev")
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(releaseKeystoreFile!!)
                storePassword = releaseKeystorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        // Side-by-side hardware trials must not replace the owner's existing automation phone app.
        create("lab") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".lab"
            versionNameSuffix = "-calls"
            matchingFallbacks += "debug"
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }
}

androidComponents {
    // The hardware stand lives in src/lab only, so its JVM tests (src/testLab) need a lab unit test task.
    beforeVariants(selector().withBuildType("lab")) { it.hostTests[HostTestBuilder.UNIT_TEST_TYPE]?.enable = true }

    val firmware = layout.dir(providers.gradleProperty("robby.moduleFirmwareDir").map { rootDir.resolve(it) })
    onVariants { variant ->
        val suffix = variant.name.replaceFirstChar(Char::uppercase)
        val compatibility = tasks.register<ModuleCompatibilityAsset>("moduleCompatibility$suffix") {
            source = rootProject.layout.projectDirectory.file("config/module-compatibility.json")
        }
        variant.sources.assets?.addGeneratedSourceDirectory(compatibility, ModuleCompatibilityAsset::output)
        // Debug never carries the firmware: it builds without one and cannot update a module.
        if (variant.buildType == "release" || variant.buildType == "lab") {
            val assets = tasks.register<ModuleFirmwareAssets>("moduleFirmware$suffix") { source = firmware }
            variant.sources.assets?.addGeneratedSourceDirectory(assets, ModuleFirmwareAssets::output)
        }
    }
}

dependencies {
    implementation(project(":core"))
    // PJSIP 2.18, null sound device, ARM64. Repackage with tools/package-pjsua2.py.
    implementation(files("libs/pjsua2-2.18-arm64.aar"))
    testImplementation(libs.kotlin.test.junit)

    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.core)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.room.runtime)
    ksp(libs.androidx.room.compiler)
}
