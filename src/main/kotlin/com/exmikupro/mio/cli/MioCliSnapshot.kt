package com.exmikupro.mio.cli

import com.intellij.openapi.project.Project
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit

/** Runs a verified formatter against a private snapshot of the editor. */
internal object MioCliSnapshot {
    fun format(
        project: Project,
        source: String,
        sourceFile: Path?,
        organizeImports: Boolean,
        cancelled: () -> Boolean,
        timeout: Duration = Duration.ofSeconds(15),
    ): String? {
        if (cancelled()) return null
        val resolution = project.getService(MioCliResolver::class.java).resolve()
        val executable = resolution.executable?.takeIf { resolution.isAvailable } ?: error(resolution.message)
        if (cancelled()) return null

        val temporary = Files.createTempDirectory("mio-ide-fmt-")
        try {
            val snapshot = Files.createDirectory(temporary.resolve("package"))
            val input = snapshot.resolve(sourceFile?.fileName?.toString()?.takeIf { it.endsWith(".mio") } ?: "source.mio")
            val directory = sourceFile?.parent
            val organize = organizeImports && directory != null && Files.isDirectory(directory)
            if (organize) {
                // Keep sibling declarations available to the compiler while keeping every original file read-only.
                Files.newDirectoryStream(checkNotNull(directory), "*.mio").use { entries ->
                    for (entry in entries) {
                        if (cancelled()) return null
                        if (entry.fileName != input.fileName && Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                            Files.copy(entry, snapshot.resolve(entry.fileName))
                        }
                    }
                }
            }
            Files.writeString(input, source)
            val options = MioCliOptions(project, directory, resolution)
            val arguments = mutableListOf(executable.toString(), "fmt", input.toString())
            if (!organize) arguments += "--no-organize-imports"
            arguments += options.arguments("fmt")
            val root = project.basePath?.let(Path::of)
            val workingDirectory = if (organize) {
                root?.takeIf { sourceFile?.startsWith(it) == true && Files.isDirectory(it) } ?: checkNotNull(directory)
            } else temporary
            val errors = temporary.resolve("stderr")
            val builder = ProcessBuilder(arguments)
                .directory(workingDirectory.toFile())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(errors.toFile())
            builder.environment().putAll(options.environment())
            val process = builder.start()
            try {
                process.outputStream.close()
                val deadline = System.nanoTime() + timeout.toNanos()
                while (!process.waitFor(50, TimeUnit.MILLISECONDS)) {
                    if (cancelled() || project.isDisposed) return null
                    check(System.nanoTime() < deadline) { "Mio 格式化超时，请重试。" }
                }
                if (cancelled() || project.isDisposed) return null
                check(process.exitValue() == 0) {
                    Files.newBufferedReader(errors).use { it.readLine() }.orEmpty()
                        .replace(input.toString(), sourceFile?.fileName?.toString() ?: "Mio")
                        .ifBlank { "Mio fmt 执行失败，请检查或升级项目的 Mio SDK。" }
                }
                val formatted = Files.readString(input)
                check(formatted.isNotBlank() || source.isBlank()) { "Mio fmt 返回空内容，请检查项目的 Mio SDK。" }
                return formatted
            } finally {
                if (process.isAlive) {
                    process.descendants().use { descendants -> descendants.forEach { it.destroyForcibly() } }
                    process.destroyForcibly()
                    process.waitFor(1, TimeUnit.SECONDS)
                }
            }
        } finally {
            temporary.toFile().deleteRecursively()
        }
    }
}
