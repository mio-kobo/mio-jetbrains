package com.exmikupro.mio.run

import com.google.gson.JsonObject
import com.google.gson.JsonParser

internal data class MioTestCase(
    val name: String,
    val path: String,
    val status: String,
    val durationMs: Long,
    val details: String,
)

internal data class MioTestPackage(val path: String, val status: String, val error: String, val tests: List<MioTestCase>)

internal data class MioTestReport(val packages: List<MioTestPackage>, val status: String) {
    companion object {
        fun parse(text: String): MioTestReport? = runCatching {
            val root = JsonParser.parseString(text).asJsonObject
            require(root.get("schema_version").asInt == 1)
            val packages = root.getAsJsonArray("packages").map { element ->
                val pkg = element.asJsonObject
                MioTestPackage(
                    pkg.requiredString("path"), pkg.requiredString("status"), pkg.error(), pkg.getAsJsonArray("tests").map {
                        val test = it.asJsonObject
                        val status = test.requiredString("status")
                        require(status in setOf("passed", "failed", "skipped", "compile_failed"))
                        val failures = test.getAsJsonArray("failures")?.map { failure -> failure.asJsonObject.message() }.orEmpty()
                        MioTestCase(
                            test.requiredString("name"), test.requiredString("path"), status,
                            test.get("duration_ms").asLong.coerceAtLeast(0),
                            (failures + test.error() + test.string("skip_reason")).filter(String::isNotBlank)
                                .distinct().joinToString("\n"),
                        )
                    },
                )
            }
            MioTestReport(packages, root.getAsJsonObject("summary").requiredString("status"))
        }.getOrNull()

        private fun JsonObject.string(key: String) = get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
            ?.asString.orEmpty()

        private fun JsonObject.requiredString(key: String) = string(key).also { require(it.isNotBlank()) }

        private fun JsonObject.error() = getAsJsonObject("error")?.message().orEmpty()

        private fun JsonObject.message(): String {
            val code = string("code")
            val message = string("message")
            return if (code.isEmpty() || message.startsWith(code)) message else "$code $message"
        }
    }
}
