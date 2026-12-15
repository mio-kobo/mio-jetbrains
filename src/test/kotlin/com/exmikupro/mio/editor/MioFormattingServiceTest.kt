package com.exmikupro.mio.editor

import com.exmikupro.mio.cli.MioCliSnapshot
import com.exmikupro.mio.diagnostics.MioSettings
import com.intellij.formatting.FormattingContext
import com.intellij.formatting.service.FormattingService
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.application.options.CodeStyle
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

class MioFormattingServiceTest : BasePlatformTestCase() {
    fun testFormatsUnsavedBufferThroughRegisteredService() = withCli { _ ->
        val file = myFixture.configureByText("format.mio", "kaku saved = 3;\n")
        val document = myFixture.editor.document
        WriteCommandAction.runWriteCommandAction(project) { document.setText("kaku   unsaved = 3;\n") }
        val formatter = FormattingService.EP_NAME.extensionList.filterIsInstance<MioFormattingService>().single()
        val context = FormattingContext.create(file, CodeStyle.getSettings(file))
        formatter.formatDocument(document, emptyList(), context, false, false)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        assertEquals("kaku unsaved = 3;\n", document.text)
    }

    fun testTerminatingFormatterTimesOutAndLeavesSourceUntouched() = withCli("sleep 5") { directory ->
        val file = directory.resolve("original.mio")
        Files.writeString(file, "saved")
        try {
            MioCliSnapshot.format(project, "unsaved", file, false, { false }, Duration.ofMillis(100))
            fail("Expected the formatter to time out")
        } catch (error: IllegalStateException) {
            assertTrue(error.message.orEmpty().contains("超时"))
        }
        assertEquals("saved", Files.readString(file))
    }

    private fun withCli(format: String = """tr -s ' ' < "${'$'}2" > "${'$'}2.out" && mv "${'$'}2.out" "${'$'}2"""", test: (Path) -> Unit) {
        val directory = Files.createTempDirectory("mio-fmt-test-")
        val cli = directory.resolve("mio")
        Files.writeString(cli, """
            #!/bin/sh
            case "${'$'}1" in
                version) echo 'mio v2.2.0-dev';;
                check) echo '{"code":"E0001","message":"probe"}' >&2; exit 1;;
                run) exit 0;;
                help) echo '--lang <locale>';;
                fmt) $format;;
                *) exit 2;;
            esac
        """.trimIndent())
        cli.toFile().setExecutable(true)
        val settings = MioSettings.getInstance(project)
        try {
            settings.executablePath = cli.toString()
            test(directory)
        } finally {
            settings.executablePath = ""
            directory.toFile().deleteRecursively()
        }
    }
}
