package com.exmikupro.mio.cli

import com.exmikupro.mio.sdk.MioSdkSelection
import com.intellij.openapi.project.Project
import java.nio.file.Files
import java.nio.file.Path
import com.intellij.DynamicBundle

internal class MioCliOptions(project: Project, sourceDirectory: Path?, private val resolution: MioCliResolution) {
    private val language = DynamicBundle.getLocale().toLanguageTag()
    private val bunko = MioSdkSelection.bunkoPath(project)
        ?: System.getenv("MIO_BUNKO")?.takeIf(String::isNotBlank)
            ?.let { runCatching { Path.of(it).toAbsolutePath().normalize() }.getOrNull() }
            ?.takeIf(Files::isDirectory)
        ?: generateSequence(sourceDirectory) { it.parent }.map { it.resolve("bunko") }
            .firstOrNull { Files.isDirectory(it.resolve("kiso")) }
        ?: project.basePath?.let { Path.of(it).resolve("bunko") }?.takeIf { Files.isDirectory(it.resolve("kiso")) }

    fun arguments(command: String): List<String> = buildList {
        if (resolution.supportsLanguageOption) {
            add("--lang=$language")
            // Trace's dispatcher requires exactly three arguments after the executable.
            if (command != "trace") bunko?.let { addAll(listOf("--bunko-root", it.toString())) }
        }
    }

    fun environment(): Map<String, String> = buildMap {
        put("MIO_LANG", language)
        bunko?.let { put("MIO_BUNKO", it.toString()) }
    }
}
