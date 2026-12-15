package com.exmikupro.mio.diagnostics

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.Computable
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Callable
import java.util.concurrent.TimeUnit

class MioDiagnosticServiceTest : BasePlatformTestCase() {
    fun testRunsConfiguredCompilerAndReusesUnchangedResult() {
        val directory = Files.createTempDirectory("mio-diagnostic-test-")
        val counter = directory.resolve("runs.txt")
        val command = directory.resolve("mio test")
        Files.writeString(
            command,
            """
                #!/bin/sh
                if [ "${'$'}1" = version ]; then echo 'Mio 0.5.0'; exit 0; fi
                if [ "${'$'}1" = run ]; then [ "${'$'}#" -eq 2 ]; exit; fi
                if grep -q '@' "${'$'}4" 2>/dev/null; then
                  echo '{"code":"E0001","severity":"error","message":"探测","labels":[]}' >&2
                  exit 1
                fi
                echo run >> '${counter.toAbsolutePath()}'
                echo '{"code":"E0101","severity":"error","message":"缺少 '\'';'\''","labels":[{"span":{"start":{"offset":5,"line":1,"column":6},"end":{"offset":5,"line":1,"column":6}},"primary":true}],"helps":[{"message":"请在此处添加 '\'';'\''"}]}' >&2
                exit 1
            """.trimIndent(),
        )
        command.toFile().setExecutable(true)
        val settings = MioSettings.getInstance(project)
        val service = project.getService(MioDiagnosticService::class.java)
        try {
            settings.executablePath = command.toString()
            val first = check(service, "/project/main.mio", "main.mio", "kaku n = 1", 1)
            val second = check(service, "/project/main.mio", "main.mio", "kaku n = 1", 2)

            assertEquals("E0101", first.diagnostic?.code)
            assertEquals(";", first.diagnostic?.message?.substringAfter("'")?.substringBefore("'"))
            assertEquals(1, Files.readAllLines(counter).size)
            assertTrue(second.generation > first.generation)
            assertTrue(service.isCurrent(second.fileKey, second.generation))
        } finally {
            settings.executablePath = ""
            service.clear()
            directory.toFile().deleteRecursively()
        }
    }

    fun testChecksUnsavedSourceWithSiblingPackageFile() {
        val directory = Files.createTempDirectory("mio 包 含空格-")
        val sourceDirectory = directory.resolve("源码")
        Files.createDirectories(sourceDirectory)
        val current = sourceDirectory.resolve("main.mio")
        val sibling = sourceDirectory.resolve("helper.mio")
        Files.writeString(current, "saved")
        Files.writeString(sibling, "sibling")
        val command = directory.resolve("mio")
        Files.writeString(
            command,
            """
                #!/bin/sh
                if [ "${'$'}1" = version ]; then echo 'Mio 0.5.0'; exit 0; fi
                if [ "${'$'}1" = run ]; then [ "${'$'}#" -eq 2 ]; exit; fi
                if [ -f "${'$'}4/probe.mio" ] || grep -q '@' "${'$'}4" 2>/dev/null; then
                  echo '{"code":"E0001","severity":"error","message":"探测","labels":[]}' >&2
                  exit 1
                fi
                test -d "${'$'}4" && test -f "${'$'}4/helper.mio" && grep -q unsaved "${'$'}4/main.mio" || exit 9
                exit 0
            """.trimIndent(),
        )
        command.toFile().setExecutable(true)
        val settings = MioSettings.getInstance(project)
        val service = project.getService(MioDiagnosticService::class.java)
        try {
            settings.executablePath = command.toString()
            val result = check(service, current.toString(), current.fileName.toString(), "unsaved", 3)
            assertNull(result.problem)
            assertNull(result.diagnostic)
            assertEquals("saved", Files.readString(current))
            assertEquals("sibling", Files.readString(sibling))
        } finally {
            settings.executablePath = ""
            service.clear()
            directory.toFile().deleteRecursively()
        }
    }

    fun testReportsAbnormalCompilerExit() {
        val directory = Files.createTempDirectory("mio-abnormal-")
        val source = directory.resolve("main.mio")
        Files.writeString(source, "")
        val command = directory.resolve("mio")
        Files.writeString(
            command,
            """
                #!/bin/sh
                if [ "${'$'}1" = version ]; then echo 'Mio 0.5.0'; exit 0; fi
                if [ "${'$'}1" = run ]; then [ "${'$'}#" -eq 2 ]; exit; fi
                if grep -q '@' "${'$'}4" 2>/dev/null; then
                  echo '{"code":"E0001","severity":"error","message":"探测","labels":[]}' >&2
                  exit 1
                fi
                echo 'compiler crashed' >&2
                exit 9
            """.trimIndent(),
        )
        command.toFile().setExecutable(true)
        val settings = MioSettings.getInstance(project)
        val service = project.getService(MioDiagnosticService::class.java)
        try {
            settings.executablePath = command.toString()
            val result = check(service, source.toString(), source.fileName.toString(), "", 4)
            assertTrue(result.problem.orEmpty().contains("compiler crashed"))
        } finally {
            settings.executablePath = ""
            service.clear()
            directory.toFile().deleteRecursively()
        }
    }
    fun testDigestCacheIsBoundedAndUpdatesAccessOrder() {
        withRecordingCompiler { service, file, count ->
            fun run(source: String) = check(service, file.toString(), file.fileName.toString(), source, 1)
            run("first")
            run("old")
            repeat(MioDiagnosticService.CACHE_CAPACITY - 2) { run("snapshot $it") }
            run(String(charArrayOf('f', 'i', 'r', 's', 't')))
            run("overflow")
            run("first")
            assertEquals(MioDiagnosticService.CACHE_CAPACITY + 1, Files.readAllLines(count).size)
            run("old")
            assertEquals(MioDiagnosticService.CACHE_CAPACITY + 2, Files.readAllLines(count).size)
        }
    }

    fun testPackageStampAndGenerationInvalidateOldResults() {
        withRecordingCompiler { service, file, count ->
            val key = file.toString()
            val name = file.fileName.toString()
            val first = check(service, key, name, "same", 1)
            val older = service.begin(key)
            val latest = service.begin(key)
            val stale = ApplicationManager.getApplication().executeOnPooledThread(Callable {
                runCatching { service.check(key, name, "same", 2, older) }.exceptionOrNull()
            }).get()
            assertInstanceOf(stale, com.intellij.openapi.progress.ProcessCanceledException::class.java)
            assertFalse(service.isCurrent(key, first.generation))
            assertTrue(service.isCurrent(key, latest))
            Files.writeString(file.resolveSibling("helper.mio"), "sibling changed")
            val last = check(service, key, name, "same", 3)
            assertTrue(service.isCurrent(key, last.generation))
            assertEquals(2, Files.readAllLines(count).size)
            service.clear()
            assertFalse(service.isCurrent(key, last.generation))
        }
    }

    fun testCancellationDestroysCompilerAndRemovesSnapshot() {
        val directory = Files.createTempDirectory("mio-diagnostic-cancel-")
        val source = directory.resolve("main.mio")
        val started = directory.resolve("started")
        val command = directory.resolve("mio")
        Files.writeString(source, "")
        Files.writeString(command, """
            #!/bin/sh
            if [ "${'$'}1" = version ]; then echo 'Mio 0.5.0'; exit 0; fi
            if [ "${'$'}1" = run ]; then [ "${'$'}#" -eq 2 ]; exit; fi
            if [ "${'$'}{4##*/}" = probe.mio ]; then echo '{"code":"E0001","message":"probe"}' >&2; exit 1; fi
            printf '%s\n%s\n' "${'$'}${'$'}" "${'$'}4" > '$started.tmp'
            mv '$started.tmp' '$started'
            sleep 30
        """.trimIndent())
        command.toFile().setExecutable(true)
        val settings = MioSettings.getInstance(project)
        val service = project.getService(MioDiagnosticService::class.java)
        val indicator = EmptyProgressIndicator()
        try {
            settings.executablePath = command.toString()
            val pending = ApplicationManager.getApplication().executeOnPooledThread(Callable {
                runCatching {
                    ProgressManager.getInstance().runProcess(
                        Computable { service.check(source.toString(), "main.mio", "unsaved", 1) }, indicator,
                    )
                }.exceptionOrNull()
            })
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!Files.exists(started) && !pending.isDone && System.nanoTime() < deadline) Thread.sleep(10)
            val (pid, path) = Files.readAllLines(started)
            indicator.cancel()
            assertInstanceOf(pending.get(3, TimeUnit.SECONDS), ProcessCanceledException::class.java)
            assertFalse(Files.exists(Path.of(path).parent.parent))
            val process = ProcessHandle.of(pid.toLong()).orElse(null)
            if (process != null) process.onExit().get(3, TimeUnit.SECONDS)
            assertEquals("", Files.readString(source))
        } finally {
            indicator.cancel()
            settings.executablePath = ""
            service.clear()
            directory.toFile().deleteRecursively()
        }
    }

    private fun withRecordingCompiler(test: (MioDiagnosticService, Path, Path) -> Unit) {
        val directory = Files.createTempDirectory("mio-diagnostic-cache-")
        val source = directory.resolve("main.mio")
        val count = directory.resolve("count")
        val command = directory.resolve("mio")
        Files.writeString(source, "")
        Files.writeString(command, """
            #!/bin/sh
            if [ "${'$'}1" = version ]; then echo 'Mio 0.5.0'; exit 0; fi
            if [ "${'$'}1" = run ]; then [ "${'$'}#" -eq 2 ]; exit; fi
            if [ "${'$'}{4##*/}" = probe.mio ]; then echo '{"code":"E0001","message":"probe"}' >&2; exit 1; fi
            echo check >> '$count'
        """.trimIndent())
        command.toFile().setExecutable(true)
        val settings = MioSettings.getInstance(project)
        val service = project.getService(MioDiagnosticService::class.java)
        try {
            settings.executablePath = command.toString()
            test(service, source, count)
        } finally {
            settings.executablePath = ""
            service.clear()
            directory.toFile().deleteRecursively()
        }
    }

    private fun check(service: MioDiagnosticService, key: String, name: String, source: String, stamp: Long) =
        ApplicationManager.getApplication().executeOnPooledThread(Callable { service.check(key, name, source, stamp) }).get()
}
