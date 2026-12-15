package com.exmikupro.mio.run

import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.FormBuilder
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JSpinner
import javax.swing.JTextField
import javax.swing.SpinnerNumberModel

class MioRunSettingsEditor(project: Project) : SettingsEditor<MioRunConfiguration>() {
    private class Binding(
        val reset: (MioRunConfiguration) -> Unit,
        val apply: (MioRunConfiguration) -> Unit,
    )

    private val bindings = mutableListOf<Binding>()
    private val mode = JComboBox(MioRunMode.entries.toTypedArray())
    private val sections = mutableListOf<Pair<JPanel, Set<MioRunMode>>>()
    private val body = Box.createVerticalBox()

    init {
        val common = FormBuilder.createFormBuilder()
        common.addLabeledComponent("模式", mode)
        browse(common, project, "目标", false, { it.targetPath }, { c, v -> c.targetPath = v })
        browse(common, project, "Mio CLI", false, { it.executablePath }, { c, v -> c.executablePath = v }, fileOnly = true)
        browse(common, project, "工作目录", true, { it.workingDirectory }, { c, v -> c.workingDirectory = v })
        body.add(common.panel)

        section("程序", MioRunMode.RUN, MioRunMode.EXEC) {
            text(this, "程序参数", { it.programArguments }, { c, v -> c.programArguments = v })
        }
        section("测试", MioRunMode.TEST) {
            text(this, "单测函数名（留空运行整包）", { it.testName }, { c, v -> c.testName = v })
            check(this, "递归测试子包", { it.options.recursiveTests }, { c, v -> c.options.recursiveTests = v })
            val jobs = JSpinner(SpinnerNumberModel(1, 1, Int.MAX_VALUE, 1))
            addLabeledComponent("并发任务", jobs)
            bindings += Binding({ jobs.value = it.options.jobs.coerceAtLeast(1) }, { it.options.jobs = jobs.value as Int })
        }
        section("构建产物", MioRunMode.BUILD) {
            browse(this, project, "输出目录（默认 build）", true,
                { it.options.outputDirectory.orEmpty() }, { c, v -> c.options.outputDirectory = v })
            text(this, "产物文件名", { it.options.artifactName.orEmpty() }, { c, v -> c.options.artifactName = v })
            choice(this, "目标平台（留空使用本机）", mioBuildTargets,
                { it.options.buildTarget.orEmpty() }, { c, v -> c.options.buildTarget = v })
            choice(this, "产物类型", listOf("", "exe", "dylib"),
                { it.options.buildKind.orEmpty() }, { c, v -> c.options.buildKind = v })
            choice(this, "输出格式", listOf("", "mochi", "dll", "object"),
                { it.options.emit.orEmpty() }, { c, v -> c.options.emit = v })
            check(this, "构建 Linux 共享库（--shared）", { it.options.shared }, { c, v -> c.options.shared = v })
            text(this, "SONAME", { it.options.soname.orEmpty() }, { c, v -> c.options.soname = v })
            text(this, "链接器", { it.options.linker.orEmpty() }, { c, v -> c.options.linker = v })
            text(this, "导出符号（--export）", { it.options.exports.orEmpty() }, { c, v -> c.options.exports = v })
            text(this, "链接输入（--link）", { it.options.linkInputs.orEmpty() }, { c, v -> c.options.linkInputs = v })
            text(this, "库搜索路径（-L）", { it.options.libraryPaths.orEmpty() }, { c, v -> c.options.libraryPaths = v })
            text(this, "链接库（-l）", { it.options.libraries.orEmpty() }, { c, v -> c.options.libraries = v })
            text(this, "Framework 搜索路径（-F）", { it.options.frameworkPaths.orEmpty() }, { c, v -> c.options.frameworkPaths = v })
            text(this, "Framework（-framework）", { it.options.frameworks.orEmpty() }, { c, v -> c.options.frameworks = v })
            text(this, "运行时库路径（--rpath）", { it.options.runtimePaths.orEmpty() }, { c, v -> c.options.runtimePaths = v })
            text(this, "符号输出文件（--emit-symbols）", { it.options.emitSymbols.orEmpty() }, { c, v -> c.options.emitSymbols = v })
        }
        section("Flight Recorder", MioRunMode.RUN, MioRunMode.BUILD) {
            val recording = JComboBox(MioRecording.entries.toTypedArray())
            addLabeledComponent("记录模式", recording)
            bindings += Binding({ recording.selectedItem = it.recording }, { it.recording = recording.selectedItem as MioRecording })
            val output = text(this, ".mttd 输出路径", { it.options.recordPath.orEmpty() }, { c, v -> c.options.recordPath = v })
            recording.addActionListener { output.isEnabled = recording.selectedItem == MioRecording.FILE }
            output.isEnabled = false
            check(this, "GC 压力模式（--gc-stress）", { it.options.gcStress }, { c, v -> c.options.gcStress = v })
            val observe = check(this, "GC 观测（--observe，仅构建支持）", { it.options.observe }, { c, v -> c.options.observe = v })
            mode.addActionListener { observe.isEnabled = mode.selectedItem == MioRunMode.BUILD }
            observe.isEnabled = false
        }
        section("Trace", MioRunMode.TRACE) {
            choice(this, "操作", mioTraceCommands, { it.options.traceCommand.orEmpty() }, { c, v -> c.options.traceCommand = v })
        }
        mode.addActionListener { updateSections() }
        updateSections()
    }

    override fun resetEditorFrom(configuration: MioRunConfiguration) {
        mode.selectedItem = configuration.mode
        bindings.forEach { it.reset(configuration) }
        updateSections()
    }

    override fun applyEditorTo(configuration: MioRunConfiguration) {
        configuration.mode = mode.selectedItem as MioRunMode
        bindings.forEach { it.apply(configuration) }
    }

    override fun createEditor(): JComponent = JBScrollPane(body).apply { border = BorderFactory.createEmptyBorder() }

    private fun updateSections() {
        sections.forEach { (panel, modes) -> panel.isVisible = mode.selectedItem in modes }
        body.revalidate()
    }

    private fun section(title: String, vararg modes: MioRunMode, configure: FormBuilder.() -> Unit) {
        val panel = FormBuilder.createFormBuilder().apply(configure).panel
        panel.border = BorderFactory.createTitledBorder(title)
        sections += panel to modes.toSet()
        body.add(panel)
    }

    private fun text(form: FormBuilder, label: String, read: (MioRunConfiguration) -> String,
                     write: (MioRunConfiguration, String) -> Unit): JTextField {
        val field = JTextField()
        form.addLabeledComponent(label, field)
        bindings += Binding({ field.text = read(it) }, { write(it, field.text.trim()) })
        return field
    }

    private fun choice(form: FormBuilder, label: String, values: List<String>, read: (MioRunConfiguration) -> String,
                       write: (MioRunConfiguration, String) -> Unit) {
        val field = JComboBox(values.toTypedArray())
        form.addLabeledComponent(label, field)
        bindings += Binding({ field.selectedItem = read(it) }, { write(it, field.selectedItem as? String ?: values.first()) })
    }

    private fun check(form: FormBuilder, label: String, read: (MioRunConfiguration) -> Boolean,
                      write: (MioRunConfiguration, Boolean) -> Unit): JCheckBox {
        val field = JCheckBox(label)
        form.addComponent(field)
        bindings += Binding({ field.isSelected = read(it) }, { write(it, field.isSelected) })
        return field
    }

    private fun browse(form: FormBuilder, project: Project, label: String, directory: Boolean,
                       read: (MioRunConfiguration) -> String, write: (MioRunConfiguration, String) -> Unit,
                       fileOnly: Boolean = false) {
        val field = TextFieldWithBrowseButton()
        val descriptor = when {
            directory -> FileChooserDescriptorFactory.singleDir()
            fileOnly -> FileChooserDescriptorFactory.singleFile()
            else -> FileChooserDescriptorFactory.createSingleFileOrFolderDescriptor()
        }
        field.addBrowseFolderListener(project, descriptor.withTitle(label))
        form.addLabeledComponent(label, field)
        bindings += Binding({ field.text = read(it) }, { write(it, field.text.trim()) })
    }
}
