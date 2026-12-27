package com.azurpilot.ghio.core.manage

import java.io.File
import kotlinx.serialization.json.*

/**
 * 首次部署时在宿主侧从 template.json 播种 config/ap.json，不依赖 PRoot 或容器已启动。
 * Seeds config/ap.json from template.json on the host during first deployment, without PRoot or a running container.
 */
internal object AndroidInstanceSeed {
    private const val ANDROID_BACKEND = "azurpilot_android"
    private val LEGACY_KEYS = listOf("Serial", "ScreenshotMethod", "ControlMethod")

    fun ensure(root: File, configDir: File) {
        val target = File(configDir, "ap.json")
        if (target.isFile) {
            val repaired = runCatching { repairLegacyNames(Json.parseToJsonElement(target.readText()).jsonObject) }.getOrNull()
            if (repaired != null && repaired.second) write(target, repaired.first)
            return
        }
        val template = File(root, "opt/azurpilot/config/template.json")
        if (!template.isFile) return
        val document = Json.parseToJsonElement(template.readText()).jsonObject
        val sectionKey = globalSectionKey(document) ?: return
        val section = document.getValue(sectionKey).jsonObject.toMutableMap()
        val emulator = (section["Emulator"] as? JsonObject).orEmpty().toMutableMap()
        emulator.putAll(mapOf(
            "Serial" to JsonPrimitive(ANDROID_BACKEND),
            "PackageName" to JsonPrimitive("com.bilibili.azurlane"),
            "ScreenshotMethod" to JsonPrimitive(ANDROID_BACKEND),
            "ControlMethod" to JsonPrimitive(ANDROID_BACKEND),
            "ScreenshotDedithering" to JsonPrimitive(false),
        ))
        val optimization = (section["Optimization"] as? JsonObject).orEmpty().toMutableMap()
        optimization.putAll(mapOf(
            "ScreenshotInterval" to JsonPrimitive(0.01),
            "CombatScreenshotInterval" to JsonPrimitive(0.3),
            "OcrDevice" to JsonPrimitive("cpu"),
            "OcrBackend" to JsonPrimitive("onnxruntime"),
        ))
        section["Emulator"] = JsonObject(emulator)
        section["Optimization"] = JsonObject(optimization)
        val updated = document.toMutableMap()
        updated[sectionKey] = JsonObject(section)
        write(target, JsonObject(updated))
    }

    private fun globalSectionKey(document: JsonObject): String? = document.entries
        .firstOrNull { (_, value) ->
            val section = value as? JsonObject ?: return@firstOrNull false
            section.containsKey("Emulator") && section.containsKey("Optimization")
        }?.key

    /** 旧版 azurpilot-android 写法修正为 azurpilot_android，返回是否有改动。 */
    private fun repairLegacyNames(document: JsonObject): Pair<JsonObject, Boolean> {
        val sectionKey = globalSectionKey(document) ?: return document to false
        val section = document.getValue(sectionKey).jsonObject.toMutableMap()
        val emulator = (section["Emulator"] as? JsonObject)?.toMutableMap() ?: return document to false
        var changed = false
        for (key in LEGACY_KEYS) {
            val value = (emulator[key] as? JsonPrimitive)?.contentOrNull ?: continue
            if (value != ANDROID_BACKEND && value.trim().lowercase().replace('-', '_') == ANDROID_BACKEND) {
                emulator[key] = JsonPrimitive(ANDROID_BACKEND)
                changed = true
            }
        }
        if (!changed) return document to false
        section["Emulator"] = JsonObject(emulator)
        val updated = document.toMutableMap()
        updated[sectionKey] = JsonObject(section)
        return JsonObject(updated) to true
    }

    private fun write(target: File, document: JsonObject) {
        target.parentFile?.mkdirs()
        val temporary = File(target.parentFile, target.name + ".tmp")
        temporary.writeText(Json { prettyPrint = true }.encodeToString(JsonObject.serializer(), document) + "\n")
        check(temporary.renameTo(target)) { "无法写入 ap.json" }
    }
}
