package com.exmikupro.mio.editor

import com.exmikupro.mio.lexer.MioTokenTypes
import com.exmikupro.mio.navigation.MioSymbolResolver
import com.exmikupro.mio.parser.MioElementTypes
import com.exmikupro.mio.semantic.MioProjectModel
import com.exmikupro.mio.semantic.MioSymbol
import com.exmikupro.mio.semantic.MioSymbolKind
import com.intellij.lang.parameterInfo.CreateParameterInfoContext
import com.intellij.lang.parameterInfo.ParameterInfoHandler
import com.intellij.lang.parameterInfo.ParameterInfoUIContext
import com.intellij.lang.parameterInfo.UpdateParameterInfoContext
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.TokenType
import com.intellij.psi.tree.IElementType

class MioParameterInfoHandler : ParameterInfoHandler<PsiElement, MioSymbol> {
    override fun findElementForParameterInfo(context: CreateParameterInfoContext): PsiElement? {
        val call = findMioCall(context.file, context.offset) ?: return null
        context.itemsToShow = arrayOf(call.symbol)
        return call.open
    }

    override fun showParameterInfo(element: PsiElement, context: CreateParameterInfoContext) =
        context.showHint(element, element.textOffset, this)

    override fun findElementForUpdatingParameterInfo(context: UpdateParameterInfoContext): PsiElement? =
        findMioCall(context.file, context.offset)?.open

    override fun updateParameterInfo(element: PsiElement, context: UpdateParameterInfoContext) {
        val call = findMioCall(context.file, context.offset)
        if (call == null || call.open != element || element.textOffset != context.parameterListStart) {
            context.removeHint()
            return
        }
        context.parameterOwner = element
        context.setCurrentParameter(call.argument)
    }

    override fun updateUI(symbol: MioSymbol, context: ParameterInfoUIContext) {
        val parameters = symbol.parameters.map { "${it.name}: ${it.type}" }
        val current = context.currentParameterIndex
        val start = if (current in parameters.indices) parameters.take(current).sumOf { it.length + 2 } else -1
        val end = if (start >= 0) start + parameters[current].length else -1
        context.setupUIComponentPresentation(
            parameters.joinToString(", ").ifEmpty { "无参数" }, start, end, !context.isUIComponentEnabled,
            false, false, context.defaultParameterColor,
        )
    }
}

internal data class MioCall(val open: PsiElement, val symbol: MioSymbol, val argument: Int)

internal fun findMioCall(file: PsiFile, offset: Int): MioCall? {
    val model = MioProjectModel.getInstance(file.project).model(file)
    val tokens = model.lexemes.asSequence().takeWhile { it.start < offset }.filterNot {
        it.type == TokenType.WHITE_SPACE || it.type == MioTokenTypes.LINE_COMMENT || it.type == MioTokenTypes.BLOCK_COMMENT
    }.toList()
    val nested = ArrayDeque<IElementType>()
    var argument = 0
    for (index in tokens.indices.reversed()) {
        val token = tokens[index]
        when (token.type) {
            MioTokenTypes.RIGHT_PAREN -> nested.addLast(MioTokenTypes.LEFT_PAREN)
            MioTokenTypes.RIGHT_BRACKET -> nested.addLast(MioTokenTypes.LEFT_BRACKET)
            MioTokenTypes.RIGHT_BRACE -> nested.addLast(MioTokenTypes.LEFT_BRACE)
            MioTokenTypes.LEFT_BRACKET, MioTokenTypes.LEFT_BRACE, MioTokenTypes.LEFT_PAREN -> {
                if (nested.isNotEmpty()) {
                    if (nested.removeLast() != token.type) return null
                    continue
                }
                if (token.type == MioTokenTypes.LEFT_BRACE) return null
                val name = tokens.getOrNull(index - 1)
                if (token.type == MioTokenTypes.LEFT_PAREN && name?.type == MioTokenTypes.IDENTIFIER) {
                    val leaf = file.findElementAt(name.start) ?: return null
                    val reference = leaf.parent.takeIf { it.node.elementType == MioElementTypes.REFERENCE } ?: leaf
                    val target = reference.reference?.resolve()
                    val symbol = target?.let(MioSymbolResolver::declaration)?.symbol
                    if (symbol?.kind == MioSymbolKind.FUNCTION) {
                        return MioCall(file.findElementAt(token.start) ?: return null, symbol, argument)
                    }
                }
                argument = 0
            }
            MioTokenTypes.COMMA -> if (nested.isEmpty()) argument++
            MioTokenTypes.SEMICOLON -> if (nested.isEmpty()) return null
        }
    }
    return null
}
