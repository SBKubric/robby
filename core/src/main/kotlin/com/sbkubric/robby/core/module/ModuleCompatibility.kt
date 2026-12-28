package com.sbkubric.robby.core.module

/** Which firmware each feature of the module needs: `config/module-compatibility.json`. */
class ModuleCompatibility private constructor(val features: List<Feature>) {
    data class Feature(val id: String, val nameRu: String, val minFirmware: FirmwareVersion)

    fun feature(id: String): Feature? = features.firstOrNull { it.id == id }

    companion object {
        const val INCOMING_BRIDGE = "incoming_bridge"
        const val FIRMWARE_UPDATE = "firmware_update"
        const val REVERSE_BRIDGE = "reverse_bridge"
        const val MAX_BYTES = 65_536

        /** Null: the table cannot be trusted, so no feature that it governs may be used. */
        fun parse(bytes: ByteArray?): ModuleCompatibility? {
            if (bytes == null || bytes.size > MAX_BYTES) return null
            val table = StrictJson.parse(bytes).fields("schema", "features") ?: return null
            if (table["schema"] != 1L) return null
            val features = (table["features"] as? List<*> ?: return null).map { row ->
                val fields = row.fields("id", "nameRu", "minFirmware") ?: return null
                Feature(
                    id = (fields["id"] as? String)?.takeIf { it.isNotBlank() } ?: return null,
                    nameRu = (fields["nameRu"] as? String)?.takeIf { it.isNotBlank() } ?: return null,
                    minFirmware = (fields["minFirmware"] as? String)?.let(FirmwareVersion::parse) ?: return null,
                )
            }
            return if (features.distinctBy { it.id }.size == features.size) ModuleCompatibility(features) else null
        }
    }
}

/**
 * Why [feature] must not be used, or null if it may. [version]: null for a module that works but has not named its firmware;
 * it counts as the lowest one.
 */
fun ModuleCompatibility?.refusal(feature: String, version: FirmwareVersion?): String? {
    val needed = this?.feature(feature)?.minFirmware ?: return "Недоступно: не удалось прочитать таблицу совместимости модуля."
    return if ((version ?: FirmwareVersion.UNKNOWN) >= needed) null else "Недоступно: нужна прошивка модуля не ниже $needed."
}
