package com.exmikupro.mio.editor

import com.exmikupro.mio.lexer.MioTokenTypes
import com.exmikupro.mio.parser.MioElementTypes
import com.intellij.lang.ASTNode
import com.intellij.lang.folding.FoldingBuilderEx
import com.intellij.lang.folding.FoldingDescriptor
import com.intellij.openapi.editor.Document
import com.intellij.psi.PsiElement
import com.intellij.psi.util.PsiTreeUtil

class MioFoldingBuilder : FoldingBuilderEx() {
    override fun buildFoldRegions(root: PsiElement, document: Document, quick: Boolean): Array<FoldingDescriptor> {
        val regions = mutableListOf<FoldingDescriptor>()
        PsiTreeUtil.processElements(root) { element ->
            val type = element.node.elementType
            val closed = when (type) {
                MioElementTypes.BLOCK -> element.lastChild?.node?.elementType == MioTokenTypes.RIGHT_BRACE
                MioTokenTypes.BLOCK_COMMENT -> element.text.endsWith("*/")
                else -> false
            }
            if (closed) {
                val range = element.textRange
                if (document.getLineNumber(range.startOffset) < document.getLineNumber(range.endOffset - 1)) {
                    regions += FoldingDescriptor(element.node, range)
                }
            }
            true
        }
        return regions.toTypedArray()
    }

    override fun getPlaceholderText(node: ASTNode): String =
        if (node.elementType == MioTokenTypes.BLOCK_COMMENT) "/* … */" else "{…}"

    override fun isCollapsedByDefault(node: ASTNode): Boolean = false
}
