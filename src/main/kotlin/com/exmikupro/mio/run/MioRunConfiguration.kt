package com.exmikupro.mio.run

import com.exmikupro.mio.MioIcons
import com.exmikupro.mio.cli.MioCliResolver
import com.exmikupro.mio.cli.MioCliOptions
import com.intellij.execution.DefaultExecutionResult
import com.intellij.execution.ExecutionResult
import com.intellij.execution.runners.ProgramRunner
import com.intellij.execution.testframework.sm.SMTestRunnerConnectionUtil
import com.intellij.execution.testframework.sm.runner.SMTRunnerConsoleProperties
import com.intellij.openapi.util.SystemInfoRt
import com.intellij.execution.ExecutionException
import com.intellij.execution.Executor
import com.intellij.execution.configurations.CommandLineState
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.execution.configurations.ConfigurationTypeBase
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.execution.configurations.RunConfigurationBase
import com.intellij.execution.configurations.RunConfigurationOptions
import com.intellij.execution.configurations.RuntimeConfigurationError
import com.intellij.execution.process.OSProcessHandler
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.openapi.project.Project
import com.intellij.util.execution.ParametersListUtil
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

class MioRunConfigurationOptions : RunConfigurationOptions() {
    var targetPath by string("")
    var executablePath by string("")
    var workingDirectory by string("")
    var programArguments by string("")
    var mode by string("")
    var testName by string("")
    var jobs by property(1)
    var recursiveTests by property(false)
    var outputDirectory by string("")
    var artifactName by string("")
    var buildTarget by string("")
    var buildKind by string("")
    var emit by string("")
    var shared by property(false)
    var soname by string("")
    var linker by string("")
    var exports by string("")
    var linkInputs by string("")
    var libraryPaths by string("")
    var libraries by string("")
    var frameworkPaths by string("")
    var frameworks by string("")
    var runtimePaths by string("")
    var emitSymbols by string("")
    var recording by string("")
    var recordPath by string("")
    var gcStress by property(false)
    var observe by property(false)
    var traceCommand by string("inspect")
}

enum class MioRunMode(val label: String) {
    RUN("运行"), BUILD("构建"), TEST("测试"), EXEC("运行 Mochi"), DISASM("反汇编"), TRACE("查看 Trace");
    override fun toString(): String = label
}

enum class MioRecording(val label: String) {
    OFF("关闭"), FILE("写入 .mttd 文件"), MEMORY("内存记录");
    override fun toString(): String = label
}

internal val mioBuildTargets = listOf("", "darwin-amd64", "darwin-arm64", "linux-amd64", "linux-arm64", "windows-amd64", "windows-arm64")
internal val mioTraceCommands = listOf("inspect", "stats", "gc", "scheduler", "check")

class MioRunConfigurationType : ConfigurationTypeBase(
    ID,
    "Mio",
    "运行、测试或构建 Mio 项目",
    MioIcons.FILE,
) {
    init {
        addFactory(object : ConfigurationFactory(this) {
            override fun createTemplateConfiguration(project: Project): RunConfiguration =
                MioRunConfiguration(project, this, "Mio")

            override fun getId(): String = ID

            override fun getOptionsClass(): Class<out RunConfigurationOptions> = MioRunConfigurationOptions::class.java
        })
    }

    companion object {
        const val ID = "MioRunConfiguration"
    }
}

class MioRunConfiguration(
    project: Project,
    factory: ConfigurationFactory,
    name: String,
) : RunConfigurationBase<MioRunConfigurationOptions>(project, factory, name) {
    init {
        isAllowRunningInParallel = true
    }

    public override fun getOptions(): MioRunConfigurationOptions = super.getOptions() as MioRunConfigurationOptions

    var targetPath: String
        get() = options.targetPath.orEmpty()
        set(value) {
            options.targetPath = value
        }

    var executablePath: String
        get() = options.executablePath.orEmpty()
        set(value) {
            options.executablePath = value
        }

    var workingDirectory: String
        get() = options.workingDirectory.orEmpty()
        set(value) {
            options.workingDirectory = value
        }

    var programArguments: String
        get() = options.programArguments.orEmpty()
        set(value) {
            options.programArguments = value
        }

    var mode: MioRunMode
        get() = MioRunMode.entries.firstOrNull { it.name == options.mode } ?: MioRunMode.RUN
        set(value) { options.mode = value.name }

    var testName: String
        get() = options.testName.orEmpty()
        set(value) { options.testName = value }

    var recording: MioRecording
        get() = MioRecording.entries.firstOrNull { it.name == options.recording } ?: MioRecording.OFF
        set(value) { options.recording = value.name }

    override fun getConfigurationEditor() = MioRunSettingsEditor(project)

    override fun checkConfiguration() {
        val target = path(targetPath, "请选择要运行的 Mio 文件或包目录。")
        if (!Files.exists(target)) throw RuntimeConfigurationError("运行目标不存在：$target")
        val extension = when (mode) {
            MioRunMode.TRACE -> ".mttd"
            MioRunMode.EXEC, MioRunMode.DISASM -> ".mochi"
            else -> ".mio"
        }
        val directoryAllowed = mode in setOf(MioRunMode.RUN, MioRunMode.BUILD, MioRunMode.TEST)
        if (!(Files.isDirectory(target) && directoryAllowed ||
                Files.isRegularFile(target) && target.fileName.toString().endsWith(extension))) {
            throw RuntimeConfigurationError("请选择 $extension 文件" + if (directoryAllowed) "或包目录。" else "。")
        }
        if (mode == MioRunMode.TEST && options.jobs < 1) {
            throw RuntimeConfigurationError("测试并发数必须是正整数。")
        }
        if (mode == MioRunMode.TEST && testName.isNotEmpty() && !testName.matches(Regex("test_[A-Za-z0-9_]*"))) {
            throw RuntimeConfigurationError("请输入完整的 test_* 函数名。")
        }
        if (mode == MioRunMode.TRACE && options.traceCommand !in mioTraceCommands) {
            throw RuntimeConfigurationError("请选择有效的 Trace 操作。")
        }
        if (mode in setOf(MioRunMode.RUN, MioRunMode.BUILD) && recording == MioRecording.FILE) {
            val trace = options.recordPath.orEmpty()
            if (trace.isNotBlank() && (!trace.endsWith(".mttd") || runCatching { Path.of(trace) }.isFailure)) {
                throw RuntimeConfigurationError("Flight Recorder 输出路径必须以 .mttd 结尾。")
            }
        }
        if (mode == MioRunMode.BUILD) {
            val artifact = options.artifactName.orEmpty()
            if (artifact.isNotBlank() && (artifact in setOf(".", "..") || '/' in artifact || '\\' in artifact ||
                    runCatching { Path.of(artifact) }.isFailure)) {
                throw RuntimeConfigurationError("产物名称必须是单个文件名。")
            }
            if (!options.outputDirectory.isNullOrBlank()) path(options.outputDirectory.orEmpty(), "构建输出目录路径无效。")
        }
        if (workingDirectory.isNotBlank()) {
            val directory = path(workingDirectory, "工作目录路径无效。")
            if (!Files.isDirectory(directory)) throw RuntimeConfigurationError("工作目录不存在：$directory")
        }
        if (executablePath.isNotBlank()) {
            val executable = path(executablePath, "Mio CLI 路径无效。")
            if (!Files.isRegularFile(executable)) throw RuntimeConfigurationError("Mio CLI 不存在：$executable")
        }
    }

    override fun getState(executor: Executor, environment: ExecutionEnvironment) = MioCommandLineState(environment, this)

    private fun path(value: String, message: String): Path = try {
        Path.of(value).toAbsolutePath().normalize()
    } catch (_: Exception) {
        throw RuntimeConfigurationError(message)
    }
}

class MioCommandLineState(
    environment: ExecutionEnvironment,
    private val configuration: MioRunConfiguration,
) : CommandLineState(environment) {
    override fun execute(executor: Executor, runner: ProgramRunner<*>): ExecutionResult {
        if (configuration.mode != MioRunMode.TEST) return super.execute(executor, runner)
        val handler = startProcess()
        val properties = SMTRunnerConsoleProperties(configuration, "Mio", executor)
        val console = SMTestRunnerConnectionUtil.createAndAttachConsole("Mio", handler, properties)
        return DefaultExecutionResult(console, handler, *createActions(console, handler, executor))
    }

    public override fun startProcess(): ProcessHandler {
        val project = configuration.project
        val resolution = project.getService(MioCliResolver::class.java).resolve(configuration.executablePath)
        val executable = resolution.executable?.takeIf { resolution.isAvailable }
            ?: throw ExecutionException(resolution.message)
        val mode = configuration.mode
        val target = Path.of(configuration.targetPath).toAbsolutePath().normalize()
        val directory = if (Files.isDirectory(target)) target else target.parent
        val workingDirectory = configuration.workingDirectory.takeIf(String::isNotBlank)?.let(Path::of)
            ?.toAbsolutePath()?.normalize() ?: directory
        val options = MioCliOptions(project, directory, resolution)
        val command = mode.name.lowercase(java.util.Locale.ROOT)
        val args = mutableListOf(command)
        if (mode == MioRunMode.TRACE) args += configuration.options.traceCommand.orEmpty()
        val commandTarget = when {
            mode != MioRunMode.TEST -> target
            configuration.options.recursiveTests -> directory.resolve("...")
            else -> directory
        }
        args += commandTarget.toString()
        args += options.arguments(command)
        when (mode) {
            MioRunMode.TEST -> {
                args += listOf("--format=json", "--color=never")
                if (configuration.options.jobs > 1) args += listOf("-j", configuration.options.jobs.toString())
                if (configuration.testName.isNotBlank()) args += "--run=^${configuration.testName}\$"
            }
            MioRunMode.BUILD -> args += configuration.buildArguments(target, workingDirectory)
            else -> Unit
        }
        if (mode == MioRunMode.RUN || mode == MioRunMode.BUILD) args += configuration.recordingArguments()
        if (mode == MioRunMode.RUN || mode == MioRunMode.EXEC) {
            val parameters = ParametersListUtil.parse(configuration.programArguments)
            if (parameters.isNotEmpty()) {
                if (resolution.supportsArgumentSeparator) args += "--"
                else if (mode == MioRunMode.EXEC || !resolution.supportsProgramArguments) {
                    throw ExecutionException("所选 Mio CLI 无法传递程序参数，请更新项目 SDK。")
                }
                args += parameters
            }
        }
        val commandLine = GeneralCommandLine()
            .withExePath(executable.toString())
            .withWorkDirectory(workingDirectory.toString())
            .withCharset(StandardCharsets.UTF_8)
            .withEnvironment(options.environment())
            .withParameters(args)
        return (if (mode == MioRunMode.TEST) MioTestProcessHandler(commandLine) else OSProcessHandler(commandLine))
            .also { it.setShouldDestroyProcessRecursively(true) }
    }
}

internal fun MioRunConfiguration.recordingArguments(): List<String> = buildList {
    when (recording) {
        MioRecording.OFF -> Unit
        MioRecording.FILE -> add(options.recordPath.orEmpty().ifBlank { null }?.let { "--record=$it" } ?: "--record")
        MioRecording.MEMORY -> add("--record-memory")
    }
    if (options.gcStress) add("--gc-stress")
    if (mode == MioRunMode.BUILD && options.observe) add("--observe")
}

internal fun MioRunConfiguration.buildArguments(target: Path, workingDirectory: Path): List<String> = buildList {
    val settings = options
    fun option(flag: String, value: String?) {
        if (!value.isNullOrBlank()) addAll(listOf(flag, value))
    }
    fun repeated(flag: String, values: String?) {
        ParametersListUtil.parse(values.orEmpty()).forEach { option(flag, it) }
    }
    option("--target", settings.buildTarget)
    option("--kind", settings.buildKind)
    if (settings.shared) add("--shared")
    option("--soname", settings.soname)
    option("--linker", settings.linker)
    settings.emit?.takeIf(String::isNotBlank)?.let { add("--emit=$it") }
    repeated("--export", settings.exports)
    repeated("--link", settings.linkInputs)
    repeated("-L", settings.libraryPaths)
    repeated("-l", settings.libraries)
    repeated("-F", settings.frameworkPaths)
    repeated("-framework", settings.frameworks)
    repeated("--rpath", settings.runtimePaths)
    option("--emit-symbols", settings.emitSymbols)

    val base = target.fileName.toString().removeSuffix(".mio")
    val suffix = when {
        settings.emit == "mochi" -> ".mochi"
        settings.emit == "dll" -> ".dll"
        settings.emit == "object" -> ".o"
        settings.shared -> ".so"
        settings.buildKind == "dylib" -> ".dylib"
        settings.buildTarget.orEmpty().startsWith("windows-") ||
            settings.buildTarget.isNullOrBlank() && SystemInfoRt.isWindows -> ".exe"
        else -> ""
    }
    val directory = workingDirectory.resolve(settings.outputDirectory.orEmpty().ifBlank { "build" }).normalize()
    val output = directory.resolve(settings.artifactName.orEmpty().ifBlank { base + suffix }).normalize()
    if (output.parent != directory || output == target) throw ExecutionException("构建产物路径无效：$output")
    try {
        Files.createDirectories(directory)
        if (Files.isSymbolicLink(output) || Files.exists(output) && Files.isSameFile(output, target)) {
            throw ExecutionException("构建产物路径指向已有链接或源文件：$output")
        }
    } catch (error: java.io.IOException) {
        throw ExecutionException("无法创建构建输出目录：$directory", error)
    }
    option("-o", output.toString())
}
