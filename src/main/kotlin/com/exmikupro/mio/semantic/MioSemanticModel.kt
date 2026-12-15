package com.exmikupro.mio.semantic

import com.exmikupro.mio.lexer.MioLexer
import com.exmikupro.mio.lexer.MioTokenTypes
import com.intellij.openapi.progress.ProgressManager
import com.intellij.psi.TokenType
import com.intellij.psi.tree.IElementType

enum class MioSymbolKind {
    VARIABLE,
    PARAMETER,
    FUNCTION,
    CONSTANT,
    STRUCT,
    ENUM,
    FIELD,
    ENUM_VARIANT,
    TYPE_PARAMETER,
}

data class MioParameter(val name: String, val type: String, val declarationOffset: Int)

data class MioSymbol(
    val name: String,
    val kind: MioSymbolKind,
    val type: String? = null,
    val parameters: List<MioParameter> = emptyList(),
    val returnType: String? = null,
    val exported: Boolean = false,
    val declarationOffset: Int = 0,
    val scopeStart: Int = 0,
    val scopeEnd: Int = Int.MAX_VALUE,
    val members: List<MioSymbol> = emptyList(),
    val documentation: String? = null,
) {
    val presentation: String
        get() = when (kind) {
            MioSymbolKind.FUNCTION -> buildString {
                append(name)
                append('(')
                append(parameters.joinToString(", ") { "${it.name}: ${it.type}" })
                append(')')
                returnType?.let { append(" -> ").append(it) }
            }
            else -> if (type.isNullOrBlank()) name else "$name: $type"
        }
}

data class MioImport(val path: String, val alias: String, val start: Int, val end: Int)

data class MioLexeme(val type: IElementType, val text: String, val start: Int, val end: Int)

class MioSemanticModel private constructor(
    val source: String,
    val imports: List<MioImport>,
    val symbols: List<MioSymbol>,
    val lexemes: List<MioLexeme>,
    internal val isReady: Boolean = true,
    internal val significantLexemes: List<MioLexeme> = emptyList(),
) {
    fun lexemeAt(offset: Int): MioLexeme? {
        val probe = if (offset == source.length && offset > 0) offset - 1 else offset
        var low = 0
        var high = lexemes.lastIndex
        while (low <= high) {
            val mid = (low + high).ushr(1)
            val token = lexemes[mid]
            when {
                probe < token.start -> high = mid - 1
                probe >= token.end -> low = mid + 1
                else -> return token
            }
        }
        return null
    }

    fun isInComment(offset: Int): Boolean = lexemeAt(offset)?.type in COMMENT_TYPES

    fun isInString(offset: Int): Boolean = lexemeAt(offset)?.type == MioTokenTypes.STRING

    fun visibleSymbols(offset: Int): List<MioSymbol> {
        val candidates = symbols.asSequence()
            .filterIndexed { index, symbol ->
                checkParsingCanceled(index)
                isVisible(symbol, offset)
            }
            .sortedWith(compareByDescending<MioSymbol> { it.scopeStart }.thenByDescending { it.declarationOffset })
        val names = HashSet<String>()
        return candidates.filter { names.add(it.name) }.toList()
    }

    private val topLevelSymbols = symbols.filter { it.scopeStart == 0 }
    private val symbolsByName = symbols.groupBy { it.name }
    private val declarations = buildMap {
        symbols.forEachIndexed { index, symbol ->
            checkParsingCanceled(index)
            putIfAbsent(symbol.declarationOffset, symbol)
            symbol.members.forEach { putIfAbsent(it.declarationOffset, it) }
        }
    }

    internal fun declarationAt(offset: Int): MioSymbol? = declarations[offset]

    internal fun visibleSymbol(name: String, offset: Int, kinds: Set<MioSymbolKind>? = null): MioSymbol? =
        symbolsByName[name]?.asSequence()
            ?.filter { isVisible(it, offset) && (kinds == null || it.kind in kinds) }
            ?.maxWithOrNull(compareBy<MioSymbol> { it.scopeStart }.thenBy { it.declarationOffset })

    private fun isVisible(symbol: MioSymbol, offset: Int): Boolean =
        offset in symbol.scopeStart..symbol.scopeEnd &&
            (symbol.scopeStart == 0 && symbol.kind in HOISTED_KINDS || symbol.declarationOffset < offset)

    fun topLevelSymbols(): List<MioSymbol> = topLevelSymbols

    companion object {
        private val COMMENT_TYPES = setOf(MioTokenTypes.LINE_COMMENT, MioTokenTypes.BLOCK_COMMENT)
        private val DECLARATIONS = setOf("waza", "kata", "sentaku", "teisu", "kaku")
        private val HOISTED_KINDS = setOf(MioSymbolKind.FUNCTION, MioSymbolKind.CONSTANT, MioSymbolKind.STRUCT, MioSymbolKind.ENUM)

        internal val PENDING = MioSemanticModel("", emptyList(), emptyList(), emptyList(), isReady = false)

        fun parse(source: String): MioSemanticModel = Parser(source).parse()
    }

    private class Parser(private val source: String) {
        private val allLexemes = tokenize(source)
        private val tokens = ArrayList<MioLexeme>()
        private val lexemeIndices = IntArray(allLexemes.size)
        private val imports = mutableListOf<MioImport>()
        private val symbols = mutableListOf<MioSymbol>()

        init {
            allLexemes.forEachIndexed { index, token ->
                checkParsingCanceled(index)
                if (token.type != TokenType.WHITE_SPACE && token.type !in COMMENT_TYPES) {
                    lexemeIndices[tokens.size] = index
                    tokens += token
                }
            }
        }

        private val braces = matchingPairs(MioTokenTypes.LEFT_BRACE, MioTokenTypes.RIGHT_BRACE)
        private val parentheses = matchingPairs(MioTokenTypes.LEFT_PAREN, MioTokenTypes.RIGHT_PAREN)

        fun parse(): MioSemanticModel {
            parseImports()
            val scopes = ArrayDeque<Int>()
            var declaration = nextDeclaration(0)
            var next = nextDeclaration(declaration + 1)
            tokens.forEachIndexed { index, token ->
                checkParsingCanceled(index)
                if (scopes.isNotEmpty() && braces[scopes.last()] == index) scopes.removeLast()
                if (braces[index] >= 0) scopes.addLast(index)
                if (index == declaration) {
                    val scope = scopes.lastOrNull()
                    when (token.text) {
                        "waza" -> parseFunction(index, next, scope)
                        "kata" -> parseAggregate(index, next, scope, MioSymbolKind.STRUCT)
                        "sentaku" -> parseAggregate(index, next, scope, MioSymbolKind.ENUM)
                        "teisu" -> parseVariable(index, next, scope, MioSymbolKind.CONSTANT)
                        "kaku" -> parseVariable(index, next, scope, MioSymbolKind.VARIABLE)
                    }
                    declaration = next
                    next = nextDeclaration(next + 1)
                }
            }
            return MioSemanticModel(source, imports, symbols, allLexemes, significantLexemes = tokens)
        }

        private fun nextDeclaration(start: Int): Int {
            for (index in start until tokens.size) {
                checkParsingCanceled(index)
                val token = tokens[index]
                if (token.type == MioTokenTypes.KEYWORD && token.text in DECLARATIONS &&
                    tokens.getOrNull(index + 1)?.type == MioTokenTypes.IDENTIFIER
                ) return index
            }
            return tokens.size
        }

        private fun parseImports() {
            tokens.forEachIndexed { index, token ->
                checkParsingCanceled(index)
                if (token.text != "yobu") return@forEachIndexed
                val pathToken = tokens.getOrNull(index + 1) ?: return@forEachIndexed
                if (pathToken.type != MioTokenTypes.STRING) return@forEachIndexed
                val path = pathToken.text.removeSurrounding("\"")
                if (!isValidImportPath(path)) return@forEachIndexed
                val end = tokens.getOrNull(index + 2)?.takeIf { it.type == MioTokenTypes.SEMICOLON }?.end ?: pathToken.end
                imports += MioImport(path, path.substringAfterLast('/'), token.start, end)
            }
        }

        private fun parseFunction(index: Int, limit: Int, scope: Int?) {
            val name = tokens.getOrNull(index + 1)?.takeIf { it.type == MioTokenTypes.IDENTIFIER } ?: return
            val openParen = findToken(index + 2, limit, MioTokenTypes.LEFT_PAREN, stopAtBrace = true) ?: return
            val closeParen = parentheses[openParen].takeIf { it in openParen + 1 until limit } ?: return
            val bodyOpen = findToken(closeParen + 1, limit, MioTokenTypes.LEFT_BRACE)
            val bodyClose = bodyOpen?.let(braces::get)?.takeIf { it >= 0 }
            val exported = tokens.getOrNull(index - 1)?.text == "koukai"
            val parameters = parseParameters(openParen + 1, closeParen)
            val headerEnd = bodyOpen ?: statementEnd(closeParen + 1, limit)
            val arrow = firstMatching(closeParen + 1, headerEnd) { it.text == "->" }
            val returnType = if (arrow < headerEnd) joinType(arrow + 1, headerEnd).ifBlank { null } else null
            symbols += MioSymbol(
                name = name.text,
                kind = MioSymbolKind.FUNCTION,
                parameters = parameters,
                returnType = returnType,
                exported = exported,
                declarationOffset = name.start,
                scopeStart = scope?.let { tokens[it].end } ?: 0,
                scopeEnd = scope?.let { tokens[braces[it]].start } ?: source.length,
                documentation = documentationBefore(index),
            )
            if (bodyOpen != null && bodyClose != null) {
                val bodyStart = tokens[bodyOpen].end
                val bodyEnd = tokens[bodyClose].start
                parameters.forEach { parameter ->
                    symbols += MioSymbol(
                        parameter.name,
                        MioSymbolKind.PARAMETER,
                        parameter.type,
                        declarationOffset = parameter.declarationOffset,
                        scopeStart = bodyStart,
                        scopeEnd = bodyEnd,
                    )
                }
                parseTypeParameters(index + 2, openParen).forEach { parameter ->
                    symbols += MioSymbol(
                        parameter.text,
                        MioSymbolKind.TYPE_PARAMETER,
                        declarationOffset = parameter.start,
                        scopeStart = name.end,
                        scopeEnd = bodyEnd,
                    )
                }
            }
        }

        private fun parseAggregate(index: Int, limit: Int, scope: Int?, kind: MioSymbolKind) {
            val name = tokens.getOrNull(index + 1)?.takeIf { it.type == MioTokenTypes.IDENTIFIER } ?: return
            val bodyOpen = findToken(index + 2, limit, MioTokenTypes.LEFT_BRACE) ?: return
            val bodyClose = braces[bodyOpen].takeIf { it in bodyOpen + 1 until limit } ?: return
            val exported = tokens.getOrNull(index - 1)?.text == "koukai"
            val members = if (kind == MioSymbolKind.STRUCT) parseStructFields(bodyOpen + 1, bodyClose) else parseEnumVariants(bodyOpen + 1, bodyClose)
            symbols += MioSymbol(
                name.text,
                kind,
                exported = exported,
                declarationOffset = name.start,
                scopeStart = scope?.let { tokens[it].end } ?: 0,
                scopeEnd = scope?.let { tokens[braces[it]].start } ?: source.length,
                members = members,
                documentation = documentationBefore(index),
            )
        }

        private fun parseVariable(index: Int, limit: Int, scope: Int?, kind: MioSymbolKind) {
            val name = tokens.getOrNull(index + 1)?.takeIf { it.type == MioTokenTypes.IDENTIFIER } ?: return
            val end = statementEnd(index + 2, limit)
            val assign = firstMatching(index + 2, end) { it.text == "=" }
            val colon = firstMatching(index + 2, assign) { it.type == MioTokenTypes.COLON }
            val type = if (colon < assign) joinType(colon + 1, assign).ifBlank { null }
                else if (assign < end) inferStructLiteralType(assign + 1, end) else null
            val exported = kind == MioSymbolKind.CONSTANT && tokens.getOrNull(index - 1)?.text == "koukai"
            symbols += MioSymbol(
                name.text,
                kind,
                type,
                exported = exported,
                declarationOffset = name.start,
                scopeStart = scope?.let { tokens[it].end } ?: 0,
                scopeEnd = scope?.let { tokens[braces[it]].start } ?: source.length,
                documentation = documentationBefore(index),
            )
        }

        private fun parseParameters(start: Int, end: Int): List<MioParameter> {
            val result = mutableListOf<MioParameter>()
            var segmentStart = start
            var depth = 0
            for (index in start..end) {
                checkParsingCanceled(index)
                val atEnd = index == end
                val token = tokens.getOrNull(index)
                if (!atEnd) {
                    if (token?.type == MioTokenTypes.LEFT_BRACKET || token?.type == MioTokenTypes.LEFT_PAREN) depth++
                    if (token?.type == MioTokenTypes.RIGHT_BRACKET || token?.type == MioTokenTypes.RIGHT_PAREN) depth--
                }
                if (atEnd || token?.type == MioTokenTypes.COMMA && depth == 0) {
                    val colon = firstMatching(segmentStart, index) { it.type == MioTokenTypes.COLON }
                    val parameterName = tokens.getOrNull(segmentStart)?.takeIf { colon < index }
                    if (parameterName?.type == MioTokenTypes.IDENTIFIER) {
                        result += MioParameter(parameterName.text, joinType(colon + 1, index).ifBlank { "?" }, parameterName.start)
                    }
                    segmentStart = index + 1
                }
            }
            return result
        }

        private fun parseStructFields(start: Int, end: Int): List<MioSymbol> {
            val result = mutableListOf<MioSymbol>()
            var index = start
            while (index < end) {
                checkParsingCanceled(index)
                val name = tokens.getOrNull(index)
                if (name?.type == MioTokenTypes.IDENTIFIER && tokens.getOrNull(index + 1)?.type == MioTokenTypes.COLON) {
                    val separator = firstMatching(index + 2, end) { it.type == MioTokenTypes.COMMA || it.type == MioTokenTypes.SEMICOLON }
                    result += MioSymbol(
                        name.text,
                        MioSymbolKind.FIELD,
                        joinType(index + 2, separator).ifBlank { null },
                        exported = true,
                        declarationOffset = name.start,
                        documentation = documentationBefore(index),
                    )
                    index = separator + 1
                } else index++
            }
            return result
        }

        private fun parseEnumVariants(start: Int, end: Int): List<MioSymbol> {
            val result = mutableListOf<MioSymbol>()
            var index = start
            while (index < end) {
                checkParsingCanceled(index)
                val token = tokens[index]
                if (token.type == MioTokenTypes.IDENTIFIER) {
                    result += MioSymbol(
                        token.text,
                        MioSymbolKind.ENUM_VARIANT,
                        exported = true,
                        declarationOffset = token.start,
                        documentation = documentationBefore(index),
                    )
                    val separator = statementEnd(index + 1, end)
                    index = separator + 1
                } else index++
            }
            return result
        }

        private fun statementEnd(start: Int, limit: Int): Int =
            firstMatching(start, limit) { it.type == MioTokenTypes.SEMICOLON }

        private inline fun firstMatching(start: Int, end: Int, matches: (MioLexeme) -> Boolean): Int {
            for (index in start until end) {
                checkParsingCanceled(index)
                if (matches(tokens[index])) return index
            }
            return end
        }

        private fun findToken(start: Int, limit: Int, type: IElementType, stopAtBrace: Boolean = false): Int? {
            for (index in start until limit) {
                checkParsingCanceled(index)
                val candidate = tokens[index].type
                if (candidate == type) return index
                if (candidate == MioTokenTypes.SEMICOLON || stopAtBrace && candidate == MioTokenTypes.LEFT_BRACE) return null
            }
            return null
        }

        private fun matchingPairs(open: IElementType, close: IElementType): IntArray {
            val stack = ArrayDeque<Int>()
            val result = IntArray(tokens.size) { -1 }
            tokens.forEachIndexed { index, token ->
                checkParsingCanceled(index)
                if (token.type == open) stack.addLast(index)
                if (token.type == close && stack.isNotEmpty()) result[stack.removeLast()] = index
            }
            return result
        }

        private fun joinType(start: Int, end: Int): String {
            if (start >= end) return ""
            return buildString {
                for (index in start until end.coerceAtMost(tokens.size)) {
                    checkParsingCanceled(index)
                    val text = tokens[index].text
                    val previous = tokens.getOrNull(index - 1)?.text
                    if (isTypeWord(text) && previous?.let(::isTypeWord) == true) append(' ')
                    append(text)
                }
            }
        }

        private fun inferStructLiteralType(start: Int, end: Int): String? {
            val first = tokens.getOrNull(start)?.takeIf { it.type == MioTokenTypes.IDENTIFIER } ?: return null
            if (tokens.getOrNull(start + 1)?.type == MioTokenTypes.LEFT_BRACE) return first.text
            val dot = tokens.getOrNull(start + 1)?.takeIf { it.type == MioTokenTypes.DOT } ?: return null
            val second = tokens.getOrNull(start + 2)?.takeIf { it.type == MioTokenTypes.IDENTIFIER } ?: return null
            if (tokens.getOrNull(start + 3)?.type != MioTokenTypes.LEFT_BRACE || start + 3 >= end) return null
            return "${first.text}${dot.text}${second.text}"
        }

        private fun parseTypeParameters(start: Int, end: Int): List<MioLexeme> {
            val open = firstMatching(start, end) { it.text == "<" }
            val close = firstMatching(open + 1, end) { it.text == ">" }
            if (close == end) return emptyList()
            val result = mutableListOf<MioLexeme>()
            var expectName = true
            for (index in open + 1 until close) {
                checkParsingCanceled(index)
                val token = tokens[index]
                if (expectName && token.type == MioTokenTypes.IDENTIFIER) {
                    result += token
                    expectName = false
                }
                if (token.type == MioTokenTypes.COMMA) expectName = true
            }
            return result
        }

        private fun documentationBefore(tokenIndex: Int): String? {
            val start = if (tokens.getOrNull(tokenIndex - 1)?.text == "koukai") tokenIndex - 1 else tokenIndex
            val comments = ArrayDeque<String>()
            var cursor = lexemeIndices[start] - 1
            while (cursor >= 0) {
                checkParsingCanceled(cursor)
                val lexeme = allLexemes[cursor--]
                if (lexeme.type == TokenType.WHITE_SPACE) {
                    val newline = lexeme.text.indexOf('\n')
                    if (newline >= 0 && lexeme.text.indexOf('\n', newline + 1) >= 0) break
                } else {
                    if (lexeme.type !in COMMENT_TYPES) break
                    comments.addFirst(cleanComment(lexeme.text))
                }
            }
            return comments.takeIf { it.isNotEmpty() }?.joinToString("\n")?.trim()?.ifBlank { null }
        }

        private fun cleanComment(text: String): String = when {
            text.startsWith("//") -> text.removePrefix("//").trim()
            text.startsWith("/*") -> text.removePrefix("/*").removeSuffix("*/")
                .lines().joinToString("\n") { it.trim().removePrefix("*").trim() }.trim()
            else -> text.trim()
        }

        private fun isTypeWord(text: String): Boolean = text.firstOrNull()?.let { it.isLetterOrDigit() || it == '_' } == true
    }
}

fun tokenize(source: String): List<MioLexeme> {
    val lexer = MioLexer()
    lexer.start(source, 0, source.length, 0)
    return buildList {
        while (lexer.tokenType != null) {
            checkParsingCanceled(size)
            add(MioLexeme(lexer.tokenType!!, source.substring(lexer.tokenStart, lexer.tokenEnd), lexer.tokenStart, lexer.tokenEnd))
            lexer.advance()
        }
    }
}

private fun checkParsingCanceled(index: Int) {
    if (index and 63 == 0) ProgressManager.checkCanceled()
}

fun isValidImportPath(path: String): Boolean {
    if (path.isBlank() || path.startsWith('/') || path.startsWith("bunko/") || '\\' in path) return false
    return path.split('/').all { part -> part.isNotBlank() && part != "." && part != ".." && part.all { it.isLetterOrDigit() || it == '_' || it == '-' } }
}
