package com.exmikupro.mio.editor

import com.exmikupro.mio.diagnostics.MioSettings
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.util.SystemInfoRt
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.nio.file.Files

class MioFormatActionTest : BasePlatformTestCase() {
    fun testRegistersFormatAction() {
        assertInstanceOf(ActionManager.getInstance().getAction("Mio.FormatFile"), MioFormatAction::class.java)
    }

    fun testFormatsUnsavedTextWithOriginalPath() {
        if (SystemInfoRt.isWindows) return
        val directory = Files.createTempDirectory("mio-format-")
        val settings = MioSettings.getInstance(project)
        val originalConfiguration = settings.executablePath
        try {
            val source = Files.writeString(directory.resolve("main file.mio"), "saved")
            val executable = Files.writeString(directory.resolve("mio"), """
                #!/bin/sh
                case "${'$'}1" in
                  version) echo 'mio v2.2.0-dev (pure Mio Native AOT; development candidate)' ;;
                  check)
                    grep -q '@' "${'$'}4" || exit 1
                    echo '{"code":"E0001","severity":"error","message":"probe"}' >&2
                    exit 1 ;;
                  run) [ "${'$'}#" -eq 2 ] || [ "${'$'}3" = -- ] ;;
                  fmt)
                    [ "${'$'}2" = --stdin ] && [ "${'$'}3" = --stdin-filepath ] && [ "${'$'}4" = '$source' ] || exit 2
                    [ "${'$'}(cat)" = 'kaku n=1;' ] || exit 2
                    echo 'kaku n = 1;' ;;
                  *) exit 2 ;;
                esac
            """.trimIndent())
            assertTrue(executable.toFile().setExecutable(true))
            settings.executablePath = executable.toString()
            assertEquals("kaku n = 1;\n", formatMioSource(project, source, "kaku n=1;", EmptyProgressIndicator()))
            assertEquals("saved", Files.readString(source))
        } finally {
            settings.executablePath = originalConfiguration
            directory.toFile().deleteRecursively()
        }
    }
}
