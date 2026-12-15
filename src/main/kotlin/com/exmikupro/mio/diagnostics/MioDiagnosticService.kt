package com.exmikupro.mio.diagnostics

import com.exmikupro.mio.cache.MioLruCache
import com.exmikupro.mio.cli.MioCliOptions
import com.exmikupro.mio.cli.MioCliResolver
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

@Service(Service.Level.PROJECT)
class MioDiagnosticService(private val project: Project) : Disposable {
    private data class FileStamp(val path: Path, val modified: FileTime, val size: Long, val identity: Any?)
    private data class CacheKey(
        val sourceHash: String,
        val sourceLength: Int,
        val executable: FileStamp,
        val options: Map<String, String>,
        val file: String,
        val packageStamp: List<FileStamp>,
    )

    private data class Running(val generation: Long, val process: Process)

    private val lock = Any()
    private var sequence = 0L
    private val generations = MioLruCache<String, Long>(256)
    private val running = HashMap<String, Running>()
    private val cache = MioLruCache<CacheKey, MioDiagnosticResult>(CACHE_CAPACITY)

    internal fun begin(fileKey: String): Long = synchronized(lock) {
        (++sequence).also { generations[fileKey] = it }
    }

    fun check(fileKey: String, fileName: String, source: String, stamp: Long): MioDiagnosticResult =
        check(fileKey, fileName, source, stamp, begin(fileKey))

    internal fun check(fileKey: String, fileName: String, source: String, stamp: Long, generation: Long): MioDiagnosticResult {
        check(!ApplicationManager.getApplication().isDispatchThread) { "Mio diagnostics must run in the background" }
        var process: Process? = null
        var temporary: Path? = null
        fun result(problem: String? = null, diagnostic: MioDiagnostic? = null) =
            MioDiagnosticResult(diagnostic, problem, stamp, generation, fileKey)
        fun requireCurrent() {
            ProgressManager.checkCanceled()
            if (!isCurrent(fileKey, generation) || project.isDisposed) throw ProcessCanceledException()
        }

        try {
            requireCurrent()
            val previous = synchronized(lock) {
                if (generations[fileKey] != generation) throw ProcessCanceledException()
                running.remove(fileKey)
            }
            previous?.process?.stop()
            val resolution = project.getService(MioCliResolver::class.java).resolve()
            val executable = resolution.executable?.takeIf { resolution.isAvailable } ?: return result(resolution.message)
            val original = runCatching { Path.of(fileKey).toAbsolutePath().normalize() }.getOrNull()
            val sourceDirectory = original?.parent
            val packageStamp = packageStamp(sourceDirectory)
            val options = MioCliOptions(project, sourceDirectory, resolution)
            val environment = options.environment()
            val bytes = source.toByteArray(Charsets.UTF_8)
            val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
            val key = CacheKey(digest, bytes.size, stamp(executable), environment, fileKey, packageStamp)
            requireCurrent()
            cache[key]?.let { return it.copy(sourceStamp = stamp, generation = generation) }

            temporary = Files.createTempDirectory("mio-ide-check-")
            val snapshot = Files.createDirectory(temporary.resolve("package"))
            val safeName = fileName.takeIf { it.endsWith(".mio") }?.let { Path.of(it).fileName.toString() } ?: "source.mio"
            val input = preparePackage(original, safeName, bytes, snapshot, packageStamp, ::requireCurrent)
            val stderr = temporary.resolve("stderr")
            val builder = ProcessBuilder(
                listOf(executable.toString(), "check", "--format=json", "--color=never", input.toString()) +
                    options.arguments("check"),
            ).redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(stderr.toFile())
            project.basePath?.let { java.io.File(it) }?.takeIf { it.isDirectory }?.let(builder::directory)
            builder.environment().putAll(environment)
            requireCurrent()
            val child = builder.start()
            process = child
            synchronized(lock) {
                if (generations[fileKey] != generation) throw ProcessCanceledException()
                running[fileKey] = Running(generation, child)
            }
            child.outputStream.close()
            val exited = child.onExit()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS)
            while (true) {
                requireCurrent()
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) return result("Mio 检查超时（${TIMEOUT_SECONDS} 秒）。")
                try {
                    exited.get(minOf(remaining, TimeUnit.MILLISECONDS.toNanos(100)), TimeUnit.NANOSECONDS)
                    break
                } catch (_: TimeoutException) {
                    // Process exit wakes the waiter immediately. Timeouts only check cancellation.
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw ProcessCanceledException(interrupted)
                }
            }
            requireCurrent()
            val exitCode = child.exitValue()
            val errorText = if (exitCode == 0) "" else Files.newInputStream(stderr).use {
                String(it.readNBytes(MAX_DIAGNOSTIC_BYTES), Charsets.UTF_8)
            }
            val checked = when (exitCode) {
                0 -> result()
                1 -> MioDiagnosticJson.parse(errorText)?.let {
                    if (input == snapshot) result("Mio 已发现包错误，但当前 CLI 未标识具体源文件，无法安全映射错误范围。")
                    else result(diagnostic = it)
                } ?: result(errorText.trim().ifEmpty { "Mio 返回了无法解析的诊断。" })
                else -> result(errorText.trim().ifEmpty { "Mio 检查进程异常退出。" })
            }

            if (packageStamp(sourceDirectory) != packageStamp) throw ProcessCanceledException()
            synchronized(lock) {
                if (generations[fileKey] != generation) throw ProcessCanceledException()
                cache[key] = checked
            }
            return checked
        } catch (cancelled: ProcessCanceledException) {
            throw cancelled
        } catch (error: Exception) {
            requireCurrent()
            LOG.info("Mio 诊断检查失败", error)
            return result("无法运行 Mio：${error.message ?: error.javaClass.simpleName}")
        } finally {
            process?.stop()
            synchronized(lock) {
                if (running[fileKey]?.generation == generation) running.remove(fileKey)
            }
            temporary?.toFile()?.deleteRecursively()
        }
    }

    fun isCurrent(fileKey: String, generation: Long): Boolean = synchronized(lock) {
        generations[fileKey] == generation
    }

    fun clear() {
        val processes = synchronized(lock) {
            generations.clear()
            cache.clear()
            running.values.map { it.process }.also { running.clear() }
        }
        if (processes.isEmpty()) return
        val stop = Runnable { processes.forEach { it.stop() } }
        val application = ApplicationManager.getApplication()
        if (application.isDispatchThread) application.executeOnPooledThread(stop) else stop.run()
    }

    override fun dispose() = clear()

    private fun preparePackage(
        original: Path?,
        safeName: String,
        source: ByteArray,
        directory: Path,
        packageStamp: List<FileStamp>,
        requireCurrent: () -> Unit,
    ): Path {
        val target = directory.resolve(safeName)
        Files.write(target, source)
        var hasSiblings = false
        for (entry in packageStamp) {
            requireCurrent()
            if (entry.path == original || entry.path.fileName.toString() == safeName) continue
            // Copies keep the compiler isolated even if the selected executable writes to its inputs.
            val sibling = directory.resolve(entry.path.fileName)
            Files.newInputStream(entry.path, LinkOption.NOFOLLOW_LINKS).use { input ->
                Files.newOutputStream(sibling).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        requireCurrent()
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                }
            }
            hasSiblings = true
        }
        return if (hasSiblings) directory else target
    }

    private fun packageStamp(parent: Path?): List<FileStamp> {
        if (parent == null) return emptyList()
        val sourceFiles = mutableListOf<FileStamp>()
        try {
            Files.newDirectoryStream(parent, "*.mio").use { entries ->
                for (entry in entries) {
                    ProgressManager.checkCanceled()
                    val attributes = Files.readAttributes(entry, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                    if (attributes.isRegularFile) sourceFiles += stamp(entry, attributes)
                }
            }
        } catch (missing: NoSuchFileException) {
            if (missing.file == parent.toString()) return emptyList()
            throw missing
        }
        return sourceFiles.sortedBy { it.path.fileName }
    }

    private fun stamp(path: Path, attributes: BasicFileAttributes = Files.readAttributes(path, BasicFileAttributes::class.java)) =
        FileStamp(path, attributes.lastModifiedTime(), attributes.size(), attributes.fileKey())

    private fun Process.stop() {
        if (!isAlive) return
        descendants().use { children -> children.forEach { it.destroyForcibly() } }
        destroyForcibly()
    }

    companion object {
        internal const val CACHE_CAPACITY = 96
        private const val TIMEOUT_SECONDS = 30L
        private const val MAX_DIAGNOSTIC_BYTES = 256 * 1024
        private val LOG = Logger.getInstance(MioDiagnosticService::class.java)
    }
}
