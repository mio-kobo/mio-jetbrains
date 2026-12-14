package com.exmikupro.mio.editor

import com.exmikupro.mio.MioFileType
import com.exmikupro.mio.cli.MioCliResolver
import com.exmikupro.mio.sdk.MioSdkSelection
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.text.StringUtil
import java.io.IOException
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

class MioFormatAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(event: AnActionEvent) {
        val file = event.getData(CommonDataKeys.VIRTUAL_FILE)
        event.presentation.isEnabledAndVisible = event.project != null &&
            event.getData(CommonDataKeys.EDITOR) != null &&
            file?.fileType == MioFileType.INSTANCE && file.isInLocalFileSystem
    }

    override fun actionPerformed(event: AnActionEvent) {
        val project = event.project ?: return
        val document = event.getData(CommonDataKeys.EDITOR)?.document ?: return
        val file = FileDocumentManager.getInstance().getFile(document) ?: return
        if (file.fileType != MioFileType.INSTANCE || !file.isInLocalFileSystem) return
        val path = file.toNioPath()
        val source = document.immutableCharSequence.toString()
        val stamp = document.modificationStamp

        ProgressManager.getInstance().run(object : Task.Backgroundable(project, TITLE, true) {
            private lateinit var formatted: String

            override fun run(indicator: ProgressIndicator) {
                formatted = StringUtil.convertLineSeparators(formatMioSource(project, path, source, indicator))
            }

            override fun onSuccess() {
                if (project.isDisposed || !file.isValid || formatted == source) return
                if (document.modificationStamp != stamp) {
                    Messages.showInfoMessage(project, "格式化期间文档已修改，请重新运行格式化。", TITLE)
                    return
                }
                if (!FileDocumentManager.getInstance().requestWriting(document, project)) return
                WriteCommandAction.runWriteCommandAction(project, TITLE, null, Runnable {
                    if (document.modificationStamp == stamp) document.setText(formatted)
                })
            }

            override fun onThrowable(error: Throwable) {
                if (!project.isDisposed) Messages.showErrorDialog(project, error.message ?: "Mio 格式化失败。", TITLE)
            }
        })
    }

    companion object {
        private const val TITLE = "格式化 Mio 文件"
    }
}

internal fun formatMioSource(project: Project, path: Path, source: String, indicator: ProgressIndicator): String {
    val resolution = project.getService(MioCliResolver::class.java).resolve()
    val executable = resolution.executable?.takeIf { resolution.isAvailable } ?: throw IOException(resolution.message)
    indicator.checkCanceled()
    val temp = Files.createTempDirectory("mio-ide-fmt-")
    try {
        val input = Files.writeString(temp.resolve("input.mio"), source, UTF_8)
        val output = temp.resolve("formatted.mio")
        val errors = temp.resolve("stderr.txt")
        val root = project.basePath?.let(Path::of)?.takeIf { path.startsWith(it) && Files.isDirectory(it) } ?: path.parent
        val builder = ProcessBuilder(executable.toString(), "fmt", "--stdin", "--stdin-filepath", path.toString())
            .directory(root.toFile())
            .redirectInput(input.toFile())
            .redirectOutput(output.toFile())
            .redirectError(errors.toFile())
        MioSdkSelection.configureEnvironment(project, builder.environment())
        val process = builder.start()
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            while (!process.waitFor(50, TimeUnit.MILLISECONDS)) {
                indicator.checkCanceled()
                if (System.nanoTime() >= deadline) throw IOException("Mio 格式化超时（30 秒）。")
            }
            indicator.checkCanceled()
            if (process.exitValue() != 0) {
                throw IOException(Files.readString(errors, UTF_8).trim().ifEmpty { "Mio 格式化进程异常退出。" })
            }
            return Files.readString(output, UTF_8)
        } finally {
            if (process.isAlive) {
                process.destroyForcibly()
                process.waitFor(1, TimeUnit.SECONDS)
            }
        }
    } finally {
        temp.toFile().deleteRecursively()
    }
}
