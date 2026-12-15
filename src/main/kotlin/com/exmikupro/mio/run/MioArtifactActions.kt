package com.exmikupro.mio.run

import com.exmikupro.mio.MioMochiFileType
import com.exmikupro.mio.MioTraceFileType
import com.intellij.execution.ProgramRunnerUtil
import com.intellij.execution.RunManager
import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile

class MioArtifactActions : DefaultActionGroup() {
    init {
        add(MioArtifactAction("Run Mochi", MioRunMode.EXEC))
        add(MioArtifactAction("Disassemble Mochi", MioRunMode.DISASM))
        mioTraceCommands.forEach { command ->
            add(MioArtifactAction("Trace · ${command.replaceFirstChar(Char::uppercaseChar)}", MioRunMode.TRACE, command))
        }
        isPopup = true
    }

    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(event: AnActionEvent) {
        event.presentation.isEnabledAndVisible = event.project != null && artifact(event) != null
    }
}

private class MioArtifactAction(title: String, private val mode: MioRunMode, private val command: String = "") :
    DumbAwareAction(title) {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(event: AnActionEvent) {
        val file = artifact(event)
        event.presentation.isEnabledAndVisible = event.project != null && file != null &&
            (mode == MioRunMode.TRACE) == (file.fileType == MioTraceFileType.INSTANCE)
    }

    override fun actionPerformed(event: AnActionEvent) {
        val project = event.project ?: return
        val file = artifact(event) ?: return
        val type = ConfigurationTypeUtil.findConfigurationType(MioRunConfigurationType::class.java)
        val name = if (command.isEmpty()) "${mode.label} · ${file.name}" else "Trace $command · ${file.name}"
        val manager = RunManager.getInstance(project)
        val settings = manager.createConfiguration(name, type.configurationFactories.single())
        (settings.configuration as MioRunConfiguration).apply {
            this.mode = this@MioArtifactAction.mode
            targetPath = file.path
            workingDirectory = file.parent.path
            options.traceCommand = command
        }
        manager.setTemporaryConfiguration(settings)
        ProgramRunnerUtil.executeConfiguration(settings, DefaultRunExecutor.getRunExecutorInstance())
    }
}

private fun artifact(event: AnActionEvent): VirtualFile? =
    event.getData(CommonDataKeys.VIRTUAL_FILE)?.takeIf {
        !it.isDirectory && it.fileSystem is LocalFileSystem &&
            (it.fileType == MioTraceFileType.INSTANCE || it.fileType == MioMochiFileType.INSTANCE)
    }
