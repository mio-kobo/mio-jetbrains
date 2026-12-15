package com.exmikupro.mio.psi

import com.exmikupro.mio.lexer.MioTokenTypes
import com.exmikupro.mio.navigation.MioIdentifierReference
import com.exmikupro.mio.navigation.MioImportReference
import com.exmikupro.mio.navigation.approvedRename
import com.exmikupro.mio.navigation.MioSymbolResolver
import com.exmikupro.mio.navigation.isMioIdentifier
import com.exmikupro.mio.navigation.localDeclaration
import com.exmikupro.mio.navigation.unsafeRename
import com.exmikupro.mio.MioFileType
import com.intellij.psi.PsiFileFactory
import com.exmikupro.mio.semantic.isValidImportPath
import com.exmikupro.mio.parser.MioElementTypes
import com.intellij.extapi.psi.ASTWrapperPsiElement
import com.intellij.lang.ASTNode
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiNamedElement
import com.intellij.psi.PsiReference
import com.intellij.util.IncorrectOperationException

class MioReferenceElement(node: ASTNode) : ASTWrapperPsiElement(node), PsiNamedElement {
    override fun getName(): String = text

    override fun setName(name: String): PsiElement {
        if (getUserData(approvedRename) != name && localDeclaration(this) == null) throw IncorrectOperationException(unsafeRename)
        return replaceIdentifier(name)
    }

    internal fun replaceIdentifier(name: String): PsiElement {
        if (!isMioIdentifier(name)) throw IncorrectOperationException(unsafeRename)
        val temporary = PsiFileFactory.getInstance(project).createFileFromText("rename.mio", MioFileType.INSTANCE, name)
        val replacement = temporary.firstChild as MioReferenceElement
        return replace(replacement)
    }

    override fun getReference(): PsiReference? {
        val leaf = firstChild ?: return null
        return when (leaf.node.elementType) {
            MioTokenTypes.IDENTIFIER -> if (MioSymbolResolver.declaration(leaf) == null) MioIdentifierReference(this) else null
            MioTokenTypes.STRING -> importReference()
            else -> null
        }
    }

    private fun importReference(): PsiReference? {
        val statement = parent?.node ?: return null
        if (statement.elementType != MioElementTypes.IMPORT ||
            statement.findChildByType(MioElementTypes.REFERENCE) != node ||
            !isValidImportPath(text.removeSurrounding("\""))
        ) return null
        val range = if (textLength >= 2) TextRange(1, textLength - 1) else TextRange.EMPTY_RANGE
        return MioImportReference(this, range)
    }
}
