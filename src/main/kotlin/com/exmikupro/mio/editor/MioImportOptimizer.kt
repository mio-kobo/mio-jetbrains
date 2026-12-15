package com.exmikupro.mio.editor

import com.exmikupro.mio.cli.MioCliSnapshot
import com.exmikupro.mio.parser.MioElementTypes
import com.exmikupro.mio.psi.MioFile
import com.exmikupro.mio.semantic.isValidImportPath
import com.exmikupro.mio.semantic.tokenize
import com.intellij.lang.ImportOptimizer
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.psi.TokenType
import java.nio.file.Path

class MioImportOptimizer : ImportOptimizer {
    override fun supports(file: PsiFile): Boolean = file is MioFile

    override fun processFile(file: PsiFile): Runnable {
        val project = file.project
        val document = PsiDocumentManager.getInstance(project).getDocument(file) ?: return Runnable {}
        val source = document.text
        val stamp = document.modificationStamp
        val imports = file.children.filter { it.node.elementType == MioElementTypes.IMPORT }.map { it.textRange }
        val fallback = organizePlainImports(source, imports.map { it.startOffset }.toSet())
        val path = file.virtualFile?.takeIf { it.fileSystem is LocalFileSystem }?.let { Path.of(it.path) }
        if (path == null || !canProjectOrganizedImports(source, imports.size)) {
            return Runnable {
                if (document.modificationStamp == stamp && document.isWritable && fallback != source) {
                    replaceImportText(document, source, fallback)
                }
            }
        }

        return Runnable {
            val app = ApplicationManager.getApplication()
            app.executeOnPooledThread {
                val organized = runCatching {
                    MioCliSnapshot.format(project, source, path, true, { project.isDisposed })
                }.getOrNull()?.let { projectOrganizedImports(source, it) } ?: fallback
                if (organized != source) {
                    app.invokeLater({
                        if (document.modificationStamp == stamp && document.isWritable) {
                            WriteCommandAction.runWriteCommandAction(project, "Optimize Mio Imports", null, {
                                replaceImportText(document, source, organized)
                            }, file)
                        }
                    }, ModalityState.nonModal(), project.disposed)
                }
            }
        }
    }
}

private val plainImport = Regex("""[ \t]*yobu[ \t]+"([^"\\]+)"[ \t]*;[ \t]*""")

private fun importPath(line: String): String? =
    plainImport.matchEntire(line)?.groupValues?.get(1)?.takeIf(::isValidImportPath)

internal fun organizePlainImports(source: String, psiImportOffsets: Set<Int>): String {
    val lines = source.split('\n')
    val edits = mutableListOf<Pair<TextRange, String>>()
    val entries = mutableListOf<Pair<String, TextRange>>()
    var offset = 0
    fun flush() {
        if (entries.size > 1) {
            val paths = entries.map { it.first }
            val sorted = paths.distinct().sortedWith(compareBy<String> { !stdlibImport(it) }.thenBy { it })
            if (!hasAliasCollision(paths)) {
                val replacement = buildList {
                    sorted.forEachIndexed { index, path ->
                        if (index > 0 && stdlibImport(sorted[index - 1]) && !stdlibImport(path)) add("")
                        add("yobu \"$path\";")
                    }
                }.joinToString("\n")
                val range = TextRange(entries.first().second.startOffset, entries.last().second.endOffset)
                if (range.substring(source) != replacement) edits += range to replacement
            }
        }
        entries.clear()
    }
    lines.forEachIndexed { index, line ->
        val lineStart = offset
        offset += line.length + 1
        if (line.isBlank()) return@forEachIndexed
        val trimmedStart = lineStart + line.indexOfFirst { !it.isWhitespace() }
        val path = importPath(line)?.takeIf { trimmedStart in psiImportOffsets }
        // A comment immediately above an import may document that exact import.
        val previous = lines.getOrNull(index - 1)?.trim().orEmpty()
        if (path == null || previous.startsWith("//") || previous.endsWith("*/")) flush()
        else entries += path to TextRange(lineStart, lineStart + line.length)
    }
    flush()
    return StringBuilder(source).apply {
        edits.asReversed().forEach { (range, text) -> replace(range.startOffset, range.endOffset, text) }
    }.toString()
}

private fun replaceImportText(document: com.intellij.openapi.editor.Document, before: String, after: String) {
    val prefix = before.commonPrefixWith(after).length
    val suffix = before.substring(prefix).commonSuffixWith(after.substring(prefix)).length
    document.replaceString(prefix, before.length - suffix, after.substring(prefix, after.length - suffix))
}

private fun hasAliasCollision(paths: List<String>): Boolean =
    paths.distinct().groupingBy { it.substringAfterLast('/') }.eachCount().values.any { it > 1 }

private fun stdlibImport(path: String): Boolean = path == "kiso" || path.startsWith("kiso/")

private data class ImportHeader(val text: String, val body: String, val count: Int)

private fun splitImportHeader(source: String): ImportHeader {
    var end = 0
    var count = 0
    for (line in source.lineSequence()) {
        if (!line.isBlank()) {
            if (importPath(line) == null) break
            count++
        }
        end = (end + line.length + 1).coerceAtMost(source.length)
    }
    return ImportHeader(source.substring(0, end), source.substring(end), count)
}

private fun canProjectOrganizedImports(source: String, count: Int): Boolean {
    val header = splitImportHeader(source)
    val paths = header.text.lineSequence().mapNotNull(::importPath).toList()
    val body = header.body.trimStart()
    return header.count == count && !hasAliasCollision(paths) && !body.startsWith("//") && !body.startsWith("/*")
}

internal fun projectOrganizedImports(source: String, formatted: String): String? {
    val before = splitImportHeader(source)
    val after = splitImportHeader(formatted)
    fun tokens(text: String) = tokenize(text).filterNot { it.type == TokenType.WHITE_SPACE }.map { it.type to it.text }
    if (tokens(before.body) != tokens(after.body)) return null
    if (before.text.lineSequence().mapNotNull(::importPath).toList() ==
        after.text.lineSequence().mapNotNull(::importPath).toList()
    ) return null
    return after.text + before.body
}
