package com.exmikupro.mio.semantic

import com.exmikupro.mio.cache.MioLruCache
import com.exmikupro.mio.sdk.MioSdkSelection
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VFileProperty
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.util.concurrency.AppExecutorUtil
import java.io.IOException
import java.lang.ref.WeakReference
import java.util.NavigableMap
import java.util.TreeMap
import java.util.concurrent.Callable

data class MioPackageInfo(val path: String, val symbols: List<MioSymbol>)
data class MioSymbolLocation(val symbol: MioSymbol, val file: PsiFile, val packagePath: String)

@Service(Service.Level.PROJECT)
class MioProjectModel(private val project: Project) : Disposable {
    private data class ModelSnapshot(val stamp: Long, val model: MioSemanticModel)
    private data class SummaryStamp(val file: Long, val document: Long?)
    private data class FileSummary(val stamp: SummaryStamp, val imports: List<MioImport>, val symbols: List<MioSymbol>)
    private data class SummaryKey(val file: VirtualFile, val exportedOnly: Boolean)
    private data class PackageKey(val root: VirtualFile, val path: String, val stamp: Long)
    private data class PackageLookup(val directory: VirtualFile?)
    private data class Catalog(val stamp: Long, val directories: NavigableMap<String, VirtualFile>) {
        val pathsByAlias = directories.keys.groupBy { it.substringAfterLast('/') }
    }
    private data class RootKey(val directory: VirtualFile?, val configured: String?, val stamp: Long)
    private data class PackageFiles(val stamp: Long, val files: List<VirtualFile>)

    private val summaries = MioLruCache<SummaryKey, FileSummary>(SUMMARY_CAPACITY)
    private val locationFiles = MioLruCache<VirtualFile, WeakReference<PsiFile>>(128)
    private val catalogs = MioLruCache<VirtualFile, Catalog>(16)
    private val roots = MioLruCache<RootKey, List<VirtualFile>>(64)
    private val resolvedPackages = MioLruCache<PackageKey, PackageLookup>(128)
    private val packageFiles = MioLruCache<VirtualFile, PackageFiles>(64)

    fun model(file: PsiFile): MioSemanticModel {
        val stamp = file.viewProvider.modificationStamp
        file.getUserData(MODEL)?.takeIf { it.stamp == stamp }?.let { return it.model }
        if (onEdt()) {
            warm(file, MODEL) { model(file) }
            return MioSemanticModel.PENDING
        }
        val parsed = MioSemanticModel.parse(file.text)
        if (file.viewProvider.modificationStamp == stamp) file.putUserData(MODEL, ModelSnapshot(stamp, parsed))
        return parsed
    }

    internal fun prefetch(file: PsiFile) {
        if (file.getUserData(MODEL)?.stamp == file.viewProvider.modificationStamp) return
        warm(file, MODEL) { model(file) }
    }

    fun packageSymbols(file: PsiFile): List<MioSymbol> {
        val model = model(file)
        if (!model.isReady) return emptyList()
        val siblings = siblings(file, "symbols") ?: return emptyList()
        return (model.topLevelSymbols().asSequence() + siblings.asSequence().flatMap { it.symbols.asSequence() })
            .distinctBy { it.name to it.kind }.toList()
    }

    fun packageSymbolLocations(file: PsiFile): List<MioSymbolLocation> {
        val name = packageName(file)
        val directory = file.virtualFile?.parent
            ?: return model(file).topLevelSymbols().map { MioSymbolLocation(it, file, name) }
        val files = files(directory) ?: return emptyList()
        return locations(files, name) ?: run {
            if (onEdt()) warm(file, "package locations") { packageSymbolLocations(file) }
            emptyList()
        }
    }

    fun importedSymbolLocations(context: PsiFile, path: String): List<MioSymbolLocation> {
        val locations = importedLocationsIfReady(context, path)
        if (locations != null) return locations
        if (onEdt()) warm(context, "locations:$path") { importedLocationsIfReady(context, path) }
        return emptyList()
    }

    private fun importedLocationsIfReady(context: PsiFile, path: String): List<MioSymbolLocation>? {
        val directories = packageDirectories(context, path) ?: return null
        val sources = ArrayList<VirtualFile>()
        for (directory in directories) {
            val files = files(directory) ?: return null
            sources += files.filter(::isBunkoSource)
        }
        return locations(sources, path, exportedOnly = true)
    }

    private fun locations(files: List<VirtualFile>, name: String, exportedOnly: Boolean = false): List<MioSymbolLocation>? {
        val results = mutableListOf<MioSymbolLocation>()
        for (file in files) {
            ProgressManager.checkCanceled()
            val summary = summary(file, exportedOnly) ?: return null
            val symbols = summary.symbols
            if (symbols.isEmpty()) continue
            val psi = locationFile(file) ?: return null
            symbols.forEach { results += MioSymbolLocation(it, psi, name) }
        }
        return results
    }

    fun packageDirectory(context: PsiFile, path: String): VirtualFile? = packageDirectories(context, path)?.firstOrNull()

    fun packageName(file: PsiFile): String {
        val directory = file.virtualFile?.parent ?: return "<default>"
        for (root in bunkoRoots(file).orEmpty()) {
            if (directory != root && directory.path.startsWith(root.path + "/")) {
                return directory.path.removePrefix(root.path + "/")
            }
        }
        return directory.name.ifBlank { "<default>" }
    }

    fun packageImports(file: PsiFile): List<MioImport> = packageImportsIfReady(file).orEmpty()

    internal fun packageImportsIfReady(file: PsiFile): List<MioImport>? {
        val model = model(file)
        if (!model.isReady) return null
        val siblings = siblingImportsIfReady(file) ?: return null
        return (model.imports.asSequence() + siblings.asSequence())
            .distinctBy { it.path }.toList()
    }

    internal fun siblingImportsIfReady(file: PsiFile): List<MioImport>? =
        siblings(file, "imports")?.flatMap { it.imports }

    private fun siblings(file: PsiFile, purpose: String): List<FileSummary>? {
        val current = file.virtualFile ?: return emptyList()
        val directory = current.parent ?: return emptyList()
        val members = files(directory) ?: return null
        val result = ArrayList<FileSummary>(members.size)
        for (member in members) {
            ProgressManager.checkCanceled()
            if (member == current) continue
            val summary = summary(member)
            if (summary == null) {
                if (onEdt()) warm(file, purpose) { siblings(file, purpose) }
                return null
            }
            result += summary
        }
        return result
    }

    /** Discover by alias first so unrelated packages are never read to answer completion. */
    fun packagesByAlias(context: PsiFile, alias: String): Sequence<MioPackageInfo> {
        val roots = bunkoRoots(context) ?: return emptySequence()
        val paths = LinkedHashSet<String>()
        for (root in roots) {
            val catalog = catalog(root) ?: return emptySequence()
            paths.addAll(catalog.pathsByAlias[alias].orEmpty())
        }
        return paths.asSequence().mapNotNull { availablePackage(context, it) }
    }

    fun availablePackage(context: PsiFile, path: String): MioPackageInfo? {
        val directories = packageDirectories(context, path) ?: return null
        for (directory in directories) {
            val files = files(directory) ?: return null
            val symbols = mutableListOf<MioSymbol>()
            for (file in files) {
                ProgressManager.checkCanceled()
                if (!isBunkoSource(file)) continue
                val summary = summary(file, exportedOnly = true)
                if (summary == null) {
                    if (onEdt()) warm(directory, "exports") { availablePackage(context, path) }
                    return null
                }
                symbols.addAll(summary.symbols)
            }
            if (symbols.isNotEmpty()) return MioPackageInfo(path, symbols)
        }
        return null
    }

    fun importPaths(context: PsiFile): List<String> = importPaths(context, "")

    fun importPaths(context: PsiFile, prefix: String): List<String> {
        val paths = sortedSetOf<String>()
        for (root in bunkoRoots(context).orEmpty()) {
            val catalog = catalog(root) ?: return emptyList()
            for (path in catalog.directories.tailMap(prefix, true).keys) {
                ProgressManager.checkCanceled()
                if (!path.startsWith(prefix)) break
                paths.add(path)
            }
        }
        return paths.toList()
    }

    private fun locationFile(file: VirtualFile): PsiFile? {
        locationFiles[file]?.get()?.takeIf { it.isValid }?.let { return it }
        val documents = PsiDocumentManager.getInstance(project)
        FileDocumentManager.getInstance().getCachedDocument(file)?.let(documents::getCachedPsiFile)
            ?.takeIf { it.isValid }?.let { return it }
        if (onEdt()) {
            warm(file, "navigation PSI") { locationFile(file) }
            return null
        }
        return PsiManager.getInstance(project).findFile(file)?.also { locationFiles[file] = WeakReference(it) }
    }

    private fun summary(file: VirtualFile, exportedOnly: Boolean = false): FileSummary? {
        val documents = PsiDocumentManager.getInstance(project)
        val document = FileDocumentManager.getInstance().getCachedDocument(file)
        val stamp = SummaryStamp(file.modificationStamp, document?.let(documents::getLastCommittedStamp))
        val key = SummaryKey(file, exportedOnly)
        summaries[key]?.takeIf { it.stamp == stamp }?.let { return it }
        if (onEdt()) {
            warm(file, key) { summary(file, exportedOnly) }
            return null
        }
        ProgressManager.checkCanceled()
        val parsed = try {
            val psi = document?.let(documents::getCachedPsiFile)
            if (psi != null) model(psi) else {
                val source = document?.let(documents::getLastCommittedText)?.toString() ?: readSource(file)
                MioSemanticModel.parse(source)
            }
        } catch (error: IOException) {
            LOG.info("无法读取 Mio 源文件 ${file.path}", error)
            return null
        }
        val symbols = parsed.topLevelSymbols()
        val summary = if (exportedOnly) FileSummary(stamp, emptyList(), symbols.filter { it.exported })
            else FileSummary(stamp, parsed.imports, symbols)
        if (file.modificationStamp == stamp.file && document?.let(documents::getLastCommittedStamp) == stamp.document) {
            summaries[key] = summary
        }
        return summary
    }

    private fun readSource(file: VirtualFile): String = file.inputStream.reader(file.charset).use { input ->
        val buffer = CharArray(8192)
        val text = buildString {
            while (true) {
                ProgressManager.checkCanceled()
                val count = input.read(buffer)
                if (count < 0) break
                append(buffer, 0, count)
            }
        }
        StringUtil.convertLineSeparators(text)
    }

    private fun files(directory: VirtualFile): List<VirtualFile>? {
        val stamp = structureStamp()
        packageFiles[directory]?.takeIf { it.stamp == stamp }?.let { return it.files }
        if (onEdt()) {
            warm(directory, "files") { files(directory) }
            return null
        }
        return directory.children.filter {
            ProgressManager.checkCanceled()
            !it.isDirectory && it.extension == "mio"
        }.also { packageFiles[directory] = PackageFiles(stamp, it) }
    }

    private fun bunkoRoots(context: PsiFile): List<VirtualFile>? {
        val directory = context.virtualFile?.parent
        val configured = MioSdkSelection.configuredBunkoPath(project)
        val key = RootKey(directory, configured?.toString(), structureStamp())
        roots[key]?.let { return it }
        if (onEdt()) {
            warm(context, "roots") { bunkoRoots(context) }
            return null
        }
        val filesystem = LocalFileSystem.getInstance()
        return buildSet {
            configured?.let(filesystem::findFileByNioFile)?.takeIf {
                it.findChild("kiso")?.findChild("math")?.children?.any(::isBunkoSource) == true
            }?.let(::add)
            System.getenv("MIO_BUNKO")?.takeIf(String::isNotBlank)
                ?.let(filesystem::findFileByPath)?.takeIf { it.isDirectory }?.let(::add)
            project.basePath?.let(filesystem::findFileByPath)
                ?.findChild("bunko")?.takeIf { it.isDirectory }?.let(::add)
            for (ancestor in generateSequence(directory) { it.parent }) {
                ProgressManager.checkCanceled()
                ancestor.findChild("bunko")?.takeIf { it.isDirectory }?.let(::add)
            }
        }.toList().also { roots[key] = it }
    }

    private fun catalog(root: VirtualFile): Catalog? {
        val stamp = structureStamp()
        catalogs[root]?.takeIf { it.stamp == stamp }?.let { return it }
        if (onEdt()) {
            warm(root, "catalog") { catalog(root) }
            return null
        }
        val directories = TreeMap<String, VirtualFile>()
        val pending = ArrayDeque<Pair<VirtualFile, String>>()
        pending += root to ""
        while (pending.isNotEmpty()) {
            ProgressManager.checkCanceled()
            val (directory, prefix) = pending.removeLast()
            val children = directory.children
            if (prefix.isNotEmpty() && children.any(::isBunkoSource)) directories[prefix] = directory
            for (child in children) {
                ProgressManager.checkCanceled()
                if (child.isDirectory && !child.`is`(VFileProperty.SYMLINK) && !child.name.startsWith('.')) {
                    pending += child to if (prefix.isEmpty()) child.name else "$prefix/${child.name}"
                }
            }
        }
        return Catalog(stamp, directories).also { catalogs[root] = it }
    }

    private fun packageDirectories(context: PsiFile, path: String): List<VirtualFile>? {
        if (!isValidImportPath(path)) return emptyList()
        val roots = bunkoRoots(context) ?: return null
        val resolved = mutableListOf<VirtualFile>()
        for (root in roots) {
            val lookup = packageLookup(root, path) ?: return null
            lookup.directory?.let(resolved::add)
        }
        return resolved
    }

    private fun packageLookup(root: VirtualFile, path: String): PackageLookup? {
        val key = PackageKey(root, path, structureStamp())
        resolvedPackages[key]?.let { return it }
        if (onEdt()) {
            warm(root, path) { packageLookup(root, path) }
            return null
        }
        var directory: VirtualFile? = root
        for (part in path.split('/')) {
            ProgressManager.checkCanceled()
            directory = directory?.findChild(part)?.takeIf { it.isDirectory } ?: break
        }
        return PackageLookup(directory?.takeIf { files(it)?.any(::isBunkoSource) == true })
            .also { resolvedPackages[key] = it }
    }

    private fun warm(owner: Any, operation: Any, action: () -> Any?) {
        ReadAction.nonBlocking(Callable {
            if (owner is PsiFile && !owner.isValid || owner is VirtualFile && !owner.isValid) null else action()
        }).expireWith(this).coalesceBy(this, owner, operation).submit(AppExecutorUtil.getAppExecutorService())
    }

    private fun onEdt(): Boolean = ApplicationManager.getApplication().isDispatchThread

    private fun structureStamp(): Long = VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS.modificationCount

    private fun isBunkoSource(file: VirtualFile): Boolean =
        !file.isDirectory && file.extension == "mio" && !file.name.endsWith("_test.mio")

    override fun dispose() {
        summaries.clear()
        locationFiles.clear()
        catalogs.clear()
        roots.clear()
        packageFiles.clear()
        resolvedPackages.clear()
    }

    companion object {
        internal const val SUMMARY_CAPACITY = 256
        private val MODEL = Key.create<ModelSnapshot>("mio.semantic.model")
        private val LOG = Logger.getInstance(MioProjectModel::class.java)

        fun getInstance(project: Project): MioProjectModel = project.getService(MioProjectModel::class.java)
    }
}
