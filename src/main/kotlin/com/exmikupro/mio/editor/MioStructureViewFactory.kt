package com.exmikupro.mio.editor

import com.exmikupro.mio.parser.MioElementTypes
import com.exmikupro.mio.psi.MioReferenceElement
import com.exmikupro.mio.semantic.MioProjectModel
import com.exmikupro.mio.semantic.MioSymbol
import com.exmikupro.mio.semantic.MioSymbolKind
import com.intellij.lang.PsiStructureViewFactory
import com.intellij.ide.structureView.StructureViewModelBase
import com.intellij.ide.structureView.StructureViewTreeElement
import com.intellij.ide.structureView.TreeBasedStructureViewBuilder
import com.intellij.ide.util.treeView.smartTree.TreeElement
import com.intellij.icons.AllIcons
import com.intellij.ide.projectView.PresentationData
import com.intellij.openapi.editor.Editor
import com.intellij.psi.NavigatablePsiElement
import com.intellij.psi.PsiFile

class MioStructureViewFactory : PsiStructureViewFactory {
    override fun getStructureViewBuilder(psiFile: PsiFile) = object : TreeBasedStructureViewBuilder() {
        override fun createStructureViewModel(editor: Editor?) =
            StructureViewModelBase(psiFile, editor, Node(psiFile)).withSuitableClasses(MioReferenceElement::class.java)

        override fun isRootNodeShown(): Boolean = false
    }

    private class Node(private val element: NavigatablePsiElement, private val symbol: MioSymbol? = null) :
        StructureViewTreeElement {
        override fun getValue() = element
        override fun navigate(requestFocus: Boolean) = element.navigate(requestFocus)
        override fun canNavigate() = element.canNavigate()
        override fun canNavigateToSource() = element.canNavigateToSource()

        override fun getPresentation() = PresentationData(symbol?.presentation ?: element.name, null, when (symbol?.kind) {
            MioSymbolKind.FUNCTION -> AllIcons.Nodes.Function
            MioSymbolKind.STRUCT -> AllIcons.Nodes.Class
            MioSymbolKind.ENUM -> AllIcons.Nodes.Enum
            MioSymbolKind.CONSTANT -> AllIcons.Nodes.Constant
            else -> AllIcons.Nodes.Variable
        }, null)

        override fun getChildren(): Array<TreeElement> {
            val file = element as? PsiFile ?: return emptyArray()
            val symbols = MioProjectModel.getInstance(file.project).model(file).topLevelSymbols()
                .associateBy { it.declarationOffset }
            return file.children.asSequence()
                .filter { it.node.elementType == MioElementTypes.DECLARATION }
                .flatMap { it.children.asSequence().filterIsInstance<MioReferenceElement>() }
                .mapNotNull { name -> symbols[name.textOffset]?.let { Node(name, it) } }
                .toList().toTypedArray()
        }
    }
}
