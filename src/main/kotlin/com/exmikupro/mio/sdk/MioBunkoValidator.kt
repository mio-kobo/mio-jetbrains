package com.exmikupro.mio.sdk

import java.nio.file.Files
import java.nio.file.Path

object MioBunkoValidator {
    fun configuredRoot(value: String): Path? = value.takeIf(String::isNotBlank)?.let {
        runCatching { Path.of(it).toAbsolutePath().normalize().takeIf { path -> problem(path) == null } }.getOrNull()
    }

    fun problem(path: Path): String? {
        val normalized = path.toAbsolutePath().normalize()
        if (!Files.isDirectory(normalized)) return "Bunko 路径不是目录：$normalized"
        return if (Files.isDirectory(normalized.resolve("kiso"))) null else "Bunko 缺少 kiso 目录：$normalized"
    }
}
