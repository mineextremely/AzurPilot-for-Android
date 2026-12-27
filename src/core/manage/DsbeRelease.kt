package com.azurpilot.ghio.core.manage

import kotlinx.serialization.json.*

internal data class DsbeRelease(val code: Long, val apk: Artifact) {
    companion object {
        const val BASE = "https://github.com/mineextremely/AzurPilot-for-Android/releases"
        const val INDEX = "$BASE/latest/download/dsbe.json"

        fun parse(text: String, abi: String): DsbeRelease {
            val data = Json.parseToJsonElement(text).jsonObject
            require(data.getValue("package").jsonPrimitive.content == "com.azurpilot.dsbe")
            require(abi == "arm64-v8a" && data.getValue("abi").jsonPrimitive.content == abi)
            val code = data.getValue("code").jsonPrimitive.long.also { require(it in 1..2100000000L) }
            val version = data.getValue("version").jsonPrimitive.content
            require(Regex("""[0-9]+[.][0-9]+[.][0-9]+[+]ds[.]$code""").matches(version))
            val hash = data.getValue("sha256").jsonPrimitive.content
            require(hash.matches(Regex("[a-f0-9]{64}")))
            val size = data.getValue("size").jsonPrimitive.long.also { require(it > 0) }
            return DsbeRelease(code, Artifact(version, "$BASE/download/dsbe-$code/DSBE-$abi.apk", hash, size))
        }
    }
}
