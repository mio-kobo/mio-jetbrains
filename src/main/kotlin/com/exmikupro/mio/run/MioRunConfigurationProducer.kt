package com.exmikupro.mio.run

import com.exmikupro.mio.lexer.MioTokenTypes
import com.exmikupro.mio.navigation.MioSymbolResolver
import com.exmikupro.mio.psi.MioFile
import com.exmikupro.mio.semantic.MioSymbolKind
import com.intellij.execution.actions.ConfigurationContext
import com.intellij.execution.actions.RunConfigurationProducer
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.openapi.util.Ref
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.PsiDirectory
import com.intellij.psi.PsiElement
import com.intellij.psi.util.PsiTreeUtil
import java.nio.file.Path

class MioRunConfigurationProducer : RunConfigurationProducer<MioRunConfiguration>(false) {
    override fun getConfigurationFactory(): ConfigurationFactory =
        ConfigurationTypeUtil.findConfigurationType(MioRunConfigurationType::class.java).configurationFactories.single()

    override fun setupConfigurationFromContext(
        configuration: MioRunConfiguration,
        context: ConfigurationContext,
        sourceElement: Ref<PsiElement>,
    ): Boolean {
        val location = context.psiLocation ?: return false
        val target = target(location) ?: return false
        configuration.targetPath = target.path.toString()
        configuration.workingDirectory = target.directory.toString()
        configuration.mode = target.mode
        configuration.testName = target.testName
        configuration.options.recursiveTests = false
        configuration.name = if (target.testName.isEmpty()) {
            "Mio ${target.mode.label} · ${target.path.fileName}"
        } else target.testName
        sourceElement.set(location)
        return true
    }

    override fun isConfigurationFromContext(configuration: MioRunConfiguration, context: ConfigurationContext): Boolean {
        val target = target(context.psiLocation ?: return false) ?: return false
        return configuration.mode == target.mode && configuration.testName == target.testName &&
            (target.mode != MioRunMode.TEST || !configuration.options.recursiveTests) &&
            runCatching { Path.of(configuration.targetPath).toAbsolutePath().normalize() == target.path }.getOrDefault(false)
    }

    private data class Target(val path: Path, val mode: MioRunMode, val directory: Path, val testName: String = "")

    private fun target(element: PsiElement): Target? {
        if (element is PsiDirectory) {
            val directory = element.virtualFile.takeIf { it.fileSystem is LocalFileSystem } ?: return null
            val sources = directory.children.filter { !it.isDirectory && it.extension == "mio" }
            if (sources.isEmpty()) return null
            val path = directory.toNioPath()
            val mode = if (sources.any { isMioTestFile(it.name) }) MioRunMode.TEST else MioRunMode.RUN
            return Target(path, mode, path)
        }
        val file = element.containingFile ?: return null
        val virtualFile = file.virtualFile?.takeIf { it.fileSystem is LocalFileSystem } ?: return null
        val path = virtualFile.toNioPath()
        val directory = path.parent ?: return null
        if (virtualFile.extension == "mochi") return Target(path, MioRunMode.EXEC, directory)
        if (file !is MioFile) return null
        if (!isMioTestFile(file.name)) return Target(path, MioRunMode.RUN, directory)
        val declaration = generateSequence(element) { it.parent }
            .firstOrNull { it.node.elementType == com.exmikupro.mio.parser.MioElementTypes.DECLARATION }
        val name = declaration?.let { node ->
            generateSequence(PsiTreeUtil.getDeepestFirst(node), PsiTreeUtil::nextLeaf)
                .takeWhile { PsiTreeUtil.isAncestor(node, it, false) }
                .firstNotNullOfOrNull(::mioTestName)
        }.orEmpty()
        return Target(directory, MioRunMode.TEST, directory, name)
    }
}

internal fun isMioTestFile(name: String): Boolean = name.endsWith("_test.mio")

internal fun mioTestName(element: PsiElement): String? {
    if (element.node.elementType != MioTokenTypes.IDENTIFIER || !element.text.startsWith("test_")) return null
    val file = element.containingFile as? MioFile ?: return null
    if (!isMioTestFile(file.name)) return null
    return MioSymbolResolver.declaration(element)?.symbol
        ?.takeIf { it.kind == MioSymbolKind.FUNCTION && it.scopeStart == 0 }?.name
}
