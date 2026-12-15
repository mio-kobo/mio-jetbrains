package com.exmikupro.mio.editor

import com.exmikupro.mio.cli.MioCliSnapshot
import com.exmikupro.mio.psi.MioFile
import com.intellij.formatting.service.AsyncDocumentFormattingService
import com.intellij.formatting.service.AsyncFormattingRequest
import com.intellij.formatting.service.FormattingService
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.text.StringUtil
import com.intellij.psi.PsiFile
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean

class MioFormattingService : AsyncDocumentFormattingService() {
    override fun canFormat(file: PsiFile): Boolean = file is MioFile

    override fun getFeatures(): Set<FormattingService.Feature> = emptySet()

    override fun getName(): String = "Mio fmt"

    override fun getNotificationGroupId(): String = "Mio Formatting"

    override fun getTimeout(): Duration = Duration.ofSeconds(40)

    override fun createFormattingTask(request: AsyncFormattingRequest): FormattingTask {
        val project = request.context.project
        val source = request.documentText
        val sourceFile = request.ioFile?.toPath()
        return object : FormattingTask {
            private val cancelled = AtomicBoolean()

            override fun isRunUnderProgress(): Boolean = !request.isQuickFormat

            override fun cancel(): Boolean {
                cancelled.set(true)
                return true
            }

            override fun run() {
                val isCancelled = {
                    ProgressManager.checkCanceled()
                    cancelled.get() || project.isDisposed
                }
                try {
                    val result = MioCliSnapshot.format(project, source, sourceFile, false, isCancelled)
                    if (result != null && !isCancelled()) request.onTextReady(StringUtil.convertLineSeparators(result))
                } catch (cancelled: ProcessCanceledException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (!isCancelled()) request.onError("无法格式化 Mio 文件", error.message.orEmpty())
                }
            }
        }
    }
}
