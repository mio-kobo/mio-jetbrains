package com.exmikupro.mio.sdk

import com.exmikupro.mio.cli.MioBinaryCompatibility
import com.exmikupro.mio.cli.MioCliProblem
import com.exmikupro.mio.cli.MioCliResolution
import com.exmikupro.mio.diagnostics.MioDiagnosticJson
import com.intellij.openapi.util.SystemInfoRt
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.io.path.absolutePathString
import kotlin.io.path.isExecutable
import kotlin.io.path.isRegularFile

object MioSdkExecutableProbe {
    fun inspect(path: Path): MioCliResolution {
        val normalized = path.toAbsolutePath().normalize()
        if (!normalized.isRegularFile()) return failure(normalized, MioCliProblem.NOT_FOUND, "找不到 Mio CLI：$normalized")
        if (!SystemInfoRt.isWindows && !normalized.isExecutable()) {
            return failure(normalized, MioCliProblem.NOT_EXECUTABLE, "Mio CLI 没有执行权限：$normalized")
        }
        MioBinaryCompatibility.inspect(normalized)?.let {
            return failure(normalized, MioCliProblem.INCOMPATIBLE, "Mio CLI 与当前平台不兼容：$it")
        }
        val version = run(normalized, listOf("version"))
            ?.takeIf { it.exitCode == 0 }
            ?.let { VERSION_BANNER.matchEntire(it.stdout.trim())?.groupValues?.get(1) }
        if (version == null) {
            return failure(normalized, MioCliProblem.VERSION_UNAVAILABLE, "该文件不是可识别的 Mio CLI，无法读取版本信息。")
        }
        val directory = Files.createTempDirectory("mio-ide-sdk-probe-")
        return try {
            val source = directory.resolve("probe.mio")
            Files.writeString(source, "@", StandardCharsets.UTF_8)
            val check = run(normalized, listOf("check", "--format=json", "--color=never", source.absolutePathString()))
            if (check == null || check.exitCode != 1 || MioDiagnosticJson.parse(check.stderr) == null) {
                failure(normalized, MioCliProblem.JSON_UNSUPPORTED, "Mio CLI 不支持 IDE 所需的 JSON 诊断。")
            } else {
                Files.writeString(source, "", StandardCharsets.UTF_8)
                val run = run(normalized, listOf("run", source.absolutePathString()))
                if (run == null || run.exitCode != 0) {
                    failure(normalized, MioCliProblem.RUN_UNSUPPORTED, "Mio CLI 不支持运行源码。")
                } else {
                    val runArguments = listOf("run", source.absolutePathString())
                    val acceptsSeparator = run(normalized, runArguments + listOf("--", ARGUMENT_PROBE))?.exitCode == 0
                    val acceptsLegacyArguments = !acceptsSeparator &&
                        run(normalized, runArguments + ARGUMENT_PROBE)?.exitCode == 0
                    MioCliResolution(
                        normalized,
                        version,
                        supportsProgramArguments = acceptsSeparator || acceptsLegacyArguments,
                        requiresProgramArgumentSeparator = acceptsSeparator,
                        hasEmbeddedBunko = hasEmbeddedBunko(normalized, source),
                    )
                }
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    private fun hasEmbeddedBunko(path: Path, source: Path): Boolean = runCatching {
        Files.writeString(source, """yobu "kiso/math";""", StandardCharsets.UTF_8)
        val executable = path.toRealPath()
        // A Core CLI can also pass this check if ../bunko is present. Isolate the
        // executable from that tree when it could affect the result.
        val probe = if (Files.isDirectory(executable.parent.resolve("../bunko"))) {
            val bin = Files.createDirectory(source.parent.resolve("bin"))
            Files.copy(executable, bin.resolve(executable.fileName), StandardCopyOption.COPY_ATTRIBUTES)
        } else {
            executable
        }
        run(probe, listOf("check", "--format=json", "--color=never", source.absolutePathString()), source.parent)
            ?.exitCode == 0
    }.getOrDefault(false)

    private fun run(path: Path, arguments: List<String>, directory: Path? = null): CommandResult? = runCatching {
        val builder = ProcessBuilder(listOf(path.absolutePathString()) + arguments)
            .directory(directory?.toFile())
            .redirectOutput(ProcessBuilder.Redirect.PIPE)
            .redirectError(ProcessBuilder.Redirect.PIPE)
        MioSdkSelection.configureEnvironment(builder.environment(), null)
        val process = builder.start()
        process.outputStream.close()
        val stdout = CompletableFuture.supplyAsync { process.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() } }
        val stderr = CompletableFuture.supplyAsync { process.errorStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() } }
        if (!process.waitFor(5, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            return@runCatching null
        }
        CommandResult(process.exitValue(), stdout.get(1, TimeUnit.SECONDS), stderr.get(1, TimeUnit.SECONDS))
    }.getOrNull()

    private fun failure(path: Path, problem: MioCliProblem, message: String) =
        MioCliResolution(path, problem = problem, message = message)

    private data class CommandResult(val exitCode: Int, val stdout: String, val stderr: String)

    private const val ARGUMENT_PROBE = "mio-ide-argument-probe"
    private val VERSION_BANNER = Regex(
        """(?:mio v|Mio v?)([0-9]+(?:\.[0-9]+){2}(?:-[0-9A-Za-z.-]+)?(?:\+[0-9A-Za-z.-]+)?)(?:[ \t]+[^\r\n]+)?""",
    )
}
