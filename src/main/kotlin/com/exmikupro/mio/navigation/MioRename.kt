package com.exmikupro.mio.navigation

import com.exmikupro.mio.lexer.MioTokenTypes
import com.exmikupro.mio.psi.MioReferenceElement
import com.exmikupro.mio.semantic.MioProjectModel
import com.exmikupro.mio.semantic.MioSymbol
import com.exmikupro.mio.semantic.MioSymbolKind
import com.exmikupro.mio.semantic.tokenize
import com.intellij.lang.refactoring.NamesValidator
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.Key
import com.intellij.patterns.PlatformPatterns
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiReference
import com.intellij.psi.TokenType
import com.intellij.psi.search.SearchScope
import com.intellij.refactoring.listeners.RefactoringElementListener
import com.intellij.refactoring.rename.RenameInputValidator
import com.intellij.refactoring.rename.RenamePsiElementProcessor
import com.intellij.usageView.UsageInfo
import com.intellij.util.IncorrectOperationException
import com.intellij.util.ProcessingContext

class MioNamesValidator : NamesValidator {
    override fun isIdentifier(name: String, project: Project?): Boolean = isMioIdentifier(name)

    override fun isKeyword(name: String, project: Project?): Boolean = tokenize(name).singleOrNull()?.type in setOf(
        MioTokenTypes.KEYWORD, MioTokenTypes.TYPE, MioTokenTypes.BOOLEAN, MioTokenTypes.NIL,
    ) || name in additionalReservedNames
}

private val additionalReservedNames = setOf("_", "yuzuru")

internal fun isMioIdentifier(name: String): Boolean =
    name.matches(Regex("[A-Za-z_][A-Za-z0-9_]*")) &&
        name !in additionalReservedNames && tokenize(name).singleOrNull()?.type == MioTokenTypes.IDENTIFIER

class MioRenameInputValidator : RenameInputValidator {
    override fun getPattern() = PlatformPatterns.psiElement(MioReferenceElement::class.java)

    override fun isInputValid(newName: String, element: PsiElement, context: ProcessingContext): Boolean =
        isMioIdentifier(newName) && (newName == element.text || newNameAvailable(element, newName))
}

class MioRenameProcessor : RenamePsiElementProcessor() {
    override fun canProcessElement(element: PsiElement): Boolean = element is MioReferenceElement

    override fun substituteElementToRename(element: PsiElement, editor: Editor?): PsiElement? {
        if (localReferences(element) != null) return element
        Messages.showErrorDialog(element.project, unsafeRename, "重命名 Mio 符号")
        return null
    }

    override fun findReferences(element: PsiElement, searchScope: SearchScope, searchInCommentsAndStrings: Boolean):
        Collection<PsiReference> = localReferences(element)?.filter { it.element.containingFile.virtualFile?.let(searchScope::contains) ?: true }
        .orEmpty()

    override fun isToSearchInComments(element: PsiElement): Boolean = false
    override fun isToSearchForTextOccurrences(element: PsiElement): Boolean = false
    override fun setToSearchInComments(element: PsiElement, enabled: Boolean) = Unit
    override fun setToSearchForTextOccurrences(element: PsiElement, enabled: Boolean) = Unit

    override fun prepareRenaming(element: PsiElement, newName: String, allRenames: MutableMap<PsiElement, String>,
                                 scope: SearchScope) {
        val references = localReferences(element)
        if (references == null || !isMioIdentifier(newName) ||
            newName != element.text && !newNameAvailable(element, newName)) {
            throw IncorrectOperationException(unsafeRename)
        }
        element.putUserData(PLAN, RenamePlan(newName, element.containingFile.viewProvider.modificationStamp))
    }

    override fun renameElement(element: PsiElement, newName: String, usages: Array<out UsageInfo>,
                               listener: RefactoringElementListener?) {
        val plan = element.getUserData(PLAN)
        element.putUserData(PLAN, null)
        if (plan == null || plan.name != newName || element !is MioReferenceElement ||
            plan.stamp != element.containingFile.viewProvider.modificationStamp
        ) throw IncorrectOperationException(unsafeRename)
        element.putUserData(approvedRename, newName)
        try {
            super.renameElement(element, newName, usages, listener)
        } finally {
            element.putUserData(approvedRename, null)
        }
    }

    private data class RenamePlan(val name: String, val stamp: Long)

    companion object {
        private val PLAN = Key.create<RenamePlan>("mio.rename.plan")
    }
}

internal val approvedRename = Key.create<String>("mio.rename.approved")

internal const val unsafeRename = "只能重命名引用明确的局部变量、常量或参数。请检查目标作用域内是否有同名符号或歧义引用。"

internal fun localDeclaration(element: PsiElement): MioSymbol? = MioSymbolResolver.declaration(element)?.symbol?.takeIf {
    it.scopeStart > 0 && it.kind in setOf(MioSymbolKind.VARIABLE, MioSymbolKind.CONSTANT, MioSymbolKind.PARAMETER)
}

private fun newNameAvailable(element: PsiElement, name: String): Boolean {
    val symbol = localDeclaration(element) ?: return false
    val file = element.containingFile
    val model = MioProjectModel.getInstance(file.project).model(file)
    // Include other parameters in the function signature, which sits outside the body.
    val function = model.symbols.firstOrNull { function ->
        function.parameters.any { it.declarationOffset == symbol.declarationOffset }
    }
    if (function?.parameters?.any { it.name == name } == true) return false
    return model.lexemes.none { it.start in symbol.scopeStart..symbol.scopeEnd && it.text == name }
}

internal fun localReferences(element: PsiElement): List<PsiReference>? {
    val symbol = localDeclaration(element) ?: return null
    val file = element.containingFile
    val model = MioProjectModel.getInstance(file.project).model(file)
    val tokens = model.lexemes.filterNot {
        it.type in setOf(TokenType.WHITE_SPACE, MioTokenTypes.LINE_COMMENT, MioTokenTypes.BLOCK_COMMENT)
    }
    val body = tokens.filter { it.start in symbol.scopeStart..symbol.scopeEnd }
    if (body.any { it.text == "awase" }) return null // Pattern bindings are outside the current semantic model.
    if (model.symbols.any {
        it.declarationOffset in symbol.scopeStart..symbol.scopeEnd &&
            it.declarationOffset != symbol.declarationOffset && it.name == symbol.name
    }) return null
    val initializerEnd = if (symbol.kind == MioSymbolKind.PARAMETER) symbol.declarationOffset else
        body.firstOrNull { it.start > symbol.declarationOffset && it.type == MioTokenTypes.SEMICOLON }?.start ?: return null
    val uses = mutableListOf<PsiReference>()
    for ((index, token) in tokens.withIndex()) {
        if (token.type != MioTokenTypes.IDENTIFIER || token.text != symbol.name ||
            token.start !in symbol.scopeStart..symbol.scopeEnd || token.start == symbol.declarationOffset) continue
        val leaf = file.findElementAt(token.start) ?: return null
        val wrapper = leaf.parent as? MioReferenceElement ?: return null
        val reference = wrapper.reference
        val target = reference?.resolve()
        if (target != element) {
            // A declaration or an independently resolved symbol can safely keep its original spelling.
            if (target == null && MioSymbolResolver.declaration(wrapper) == null) return null
            continue
        }
        val previous = tokens.getOrNull(index - 1)?.type
        val next = tokens.getOrNull(index + 1)?.type
        if (token.start < initializerEnd || previous in setOf(MioTokenTypes.DOT, MioTokenTypes.COLON) ||
            next in setOf(MioTokenTypes.COLON, MioTokenTypes.DOT, MioTokenTypes.LEFT_BRACE) ||
            tokens.getOrNull(index - 1)?.text in setOf("->", "<")
        ) return null
        uses += reference
    }
    return uses
}
