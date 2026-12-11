package top.mcfpp.lsp

import top.mcfpp.syntax.IdentifierSyntax

import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionItemKind
import org.eclipse.lsp4j.CompletionList
import org.eclipse.lsp4j.CompletionParams
import org.eclipse.lsp4j.InsertTextFormat
import org.eclipse.lsp4j.MarkupContent
import org.eclipse.lsp4j.MarkupKind
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.SymbolKind
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.jsonrpc.messages.Either
import top.mcfpp.language.ContextBuiltins
import top.mcfpp.language.DocumentationMarkdown
import top.mcfpp.language.TemplateParentSite
import top.mcfpp.language.VersionPreprocessor

internal class MCFPPCompletionHandler(private val workspace: MCFPPWorkspaceView) {
    private val imports = MCFPPImportCompletions(workspace)

    private enum class CompletionContext {
        DEFAULT,
        VALUE,
        TYPE
    }

    fun completion(params: CompletionParams, analysis: MCFPPDocumentAnalysis): Either<List<CompletionItem>, CompletionList> =
        buildCompletions(params, analysis)

    private fun buildCompletions(
        params: CompletionParams,
        analysis: MCFPPDocumentAnalysis
    ): Either<List<CompletionItem>, CompletionList> {
        val offset = MCFPPTextChanges.positionToOffset(analysis.text, params.position)
        val directiveStart = VersionPreprocessor.directivePrefixStart(analysis.text, offset)
        if (directiveStart >= 0) {
            val start = offsetToPosition(analysis.text, directiveStart)
            val items = listOf(
                "#if" to "#if MC >= \${1:26.3}",
                "#elif" to "#elif MC >= \${1:26.1}",
                "#else" to "#else",
                "#endif" to "#endif"
            ).map { (label, snippet) ->
                CompletionItem(label).apply {
                    kind = CompletionItemKind.Keyword
                    detail = "Minecraft version conditional compilation"
                    insertTextFormat = InsertTextFormat.Snippet
                    textEdit = Either.forLeft(TextEdit(
                        Range(start, params.position), snippet
                    ))
                }
            }
            return Either.forLeft(items)
        }
        imports.at(analysis, params.position, offset)?.let { return Either.forLeft(it) }
        workspace.annotations.completion(analysis, params.position)?.let { return Either.forLeft(it) }
        workspace.resources.completions(analysis, params.position)?.let {
            return Either.forLeft(it)
        }
        when (params.context?.triggerCharacter) {
            "\"", "'" -> return Either.forLeft(emptyList())
            "@" -> return Either.forLeft(emptyList())
        }
        TemplateParentSite.at(analysis.analysisText, offset)?.let {
            return Either.forLeft(parentCompletions(analysis, params.position, it))
        }
        val receiver = analysis.receiverBefore(params.position)
        val templates by lazy { workspace.templateContext(analysis) }
        if (receiver == null) templateCompletions(analysis, params.position, templates)?.let {
            return Either.forLeft(it)
        }
        val context = determineCompletionContext(analysis, params.position)
        val namespaceQualifier = workspace.namespaceQualifierBefore(analysis, params.position, context == CompletionContext.TYPE)
        val expected by lazy {
            if (receiver == null && context != CompletionContext.TYPE)
                expectedValueTypes(analysis, params.position, templates.first, context) else emptyList()
        }
        val ranking = MCFPPCompletionRanking(workspace, analysis, params.position) { expected }
        fun ranked(symbol: MCFPPSymbol) = ranking.symbol(symbolCompletion(symbol), symbol)
        val enumOwner = receiver?.takeIf { context == CompletionContext.TYPE }?.let {
            val owner = declaredTypeReceiver(analysis, params.position) ?: it
            workspace.enumDeclaration(analysis, owner)
        }
        val items = if (enumOwner != null) {
            workspace.enumMembers(enumOwner).map(::ranked)
        } else if (receiver != null) {
            memberItems(analysis, receiver, params.position)
        } else if (namespaceQualifier != null) {
            val namespace = resolveNamespaceQualifier(analysis, namespaceQualifier.spelling)
            val symbols = workspace.declarationsForDocument(analysis)
                .filter { it.topLevel && it.namespaceName == namespace &&
                    (context != CompletionContext.TYPE || it.kind in TYPE_DEFINITION_SYMBOL_KINDS) }
            if (context == CompletionContext.TYPE) {
                val locals = visibleSymbolsForCompletion(analysis, params.position)
                    .filter { it.kind == SymbolKind.TypeParameter }.mapTo(hashSetOf()) { it.name }
                imports.qualifiedTypes(analysis, params.position, namespaceQualifier, namespace, symbols, locals) { symbol, needsImport ->
                    ranking.symbol(symbolCompletion(symbol), symbol, autoImport = needsImport)
                }
            } else symbols.map(::ranked)
        } else if (context == CompletionContext.TYPE) {
            buildList {
                addAll(MCFPPDocumentIndex.builtinTypes.map { typeCompletion(it) })
                addAll(top.mcfpp.language.VectorTypes.typeSuggestions(analysis.targetVersion).map { typeCompletion(it) })
                addAll(
                    globalCompletionItems(analysis, ranking) { it.kind in TYPE_DEFINITION_SYMBOL_KINDS }
                )
                addAll(
                    visibleSymbolsForCompletion(analysis, params.position)
                        .filter { it.kind == SymbolKind.TypeParameter }
                        .map(::ranked)
                )
            }
        } else {
            buildList {
                addAll(MCFPPDocumentIndex.keywords
                    .filter { context != CompletionContext.VALUE || it in top.mcfpp.language.CompletionScope.VALUE_KEYWORDS }
                    .map { keywordCompletion(it) })
                addAll(MCFPPDocumentIndex.builtinValues.map { valueCompletion(it) })
                addAll(top.mcfpp.language.VectorTypes.constructorSuggestions(analysis.targetVersion).map { name ->
                    ranked(requireNotNull(MCFPPVectors.constructor(name, analysis.targetVersion)))
                })
                addAll(expected.flatMap { MCFPPLiteralTypes.values(workspace.expandTypeAlias(analysis, it)) }.distinct().map { value ->
                    ranking.contextual(CompletionItem(value).apply {
                        kind = if (MCFPPLiteralTypes.enumMember(value) != null) CompletionItemKind.EnumMember else CompletionItemKind.Value
                    })
                })
                addAll(workspace.contextualEnumMembers(analysis, params.position).map(::ranked))
                addAll(MCFPPDocumentIndex.referenceFactories.map { name -> CompletionItem(name).apply {
                    kind = CompletionItemKind.Function
                    detail = "Create a reference from an explicit Minecraft address"
                } })
                addAll(globalCompletionItems(analysis, ranking) {
                    it.kind !in TYPE_DEFINITION_SYMBOL_KINDS || it.name !in BUILTIN_RECEIVER_TYPES
                })
                analysis.innermostTypeScope(params.position)?.name?.let { currentType ->
                    addAll(
                        workspace.accessibleMemberSymbolsForType(analysis, currentType, params.position)
                            .filter { it.kind != SymbolKind.Constructor }
                            .map(::ranked)
                    )
                }
                addAll(visibleSymbolsForCompletion(analysis, params.position).map(::ranked))
            }
        }
        val escaped = if (receiver != null) escapedIdentifierRange(analysis.line(params.position.line), params.position.character) else null
        if (escaped != null) items.forEach { item ->
            val line = params.position.line
            item.textEdit = Either.forLeft(TextEdit(Range(Position(line, escaped.first), Position(line, escaped.last + 1)),
                item.insertText ?: item.label))
        }
        val visible = if (receiver != null) items.distinctBy { it.label to it.kind } else
            items.onEach { if (it.sortText == null) ranking.builtin(it) }.sortedBy { it.sortText }.distinctBy { it.label to it.kind }
        val autoImports = if (receiver == null && namespaceQualifier == null)
            imports.symbols(analysis, params.position, visible, ranking) {
                context != CompletionContext.TYPE || it.kind in TYPE_DEFINITION_SYMBOL_KINDS
            } else emptyList()
        val completions = visible + autoImports.sortedBy { it.sortText }
        if (context != CompletionContext.TYPE) return Either.forLeft(completions)
        val line = analysis.line(params.position.line)
        val caret = params.position.character.coerceIn(0, line.length)
        val start = escapedIdentifierRange(line, caret)?.first ?: line.sourceIdentifierStart(caret) ?: caret
        val prefix = line.substring(start, caret).removePrefix("`")
        return Either.forLeft(completions.filter { it.label.startsWith(prefix, ignoreCase = true) })
    }

    private fun parentCompletions(analysis: MCFPPDocumentAnalysis, position: Position, site: TemplateParentSite): List<CompletionItem> {
        val inheritance = MCFPPTemplateInheritance(workspace, analysis)
        val isParent: (MCFPPSymbol) -> Boolean = { inheritance.candidate(it, site.child(), site.entity()) }
        val namespace = site.qualifier()?.let { resolveNamespaceQualifier(analysis, it) }
        val ranking = MCFPPCompletionRanking(workspace, analysis, position)
        val available = if (namespace == null) globalCompletionItems(analysis, ranking, isParent)
            else workspace.declarationsForDocument(analysis)
                .filter { it.topLevel && it.namespaceName == namespace && isParent(it) }
                .map { ranking.symbol(symbolCompletion(it), it) }
        val visible = available.filter { it.label.startsWith(site.prefix(), ignoreCase = true) }.sortedBy { it.sortText }.distinctBy { it.label }
        visible.forEach {
            it.textEdit = Either.forLeft(TextEdit(Range(offsetToPosition(analysis.text, site.start()), position),
                it.insertText ?: it.label))
        }
        return if (namespace == null) visible + imports.symbols(analysis, position, visible, ranking, isParent).sortedBy { it.sortText } else visible
    }

    fun memberItems(
        analysis: MCFPPDocumentAnalysis,
        receiver: String,
        position: Position
    ): List<CompletionItem> {
        val receiverType = workspace.calls.resolveReceiverTypeAt(analysis, receiver, position) ?: return emptyList()
        val constant = workspace.calls.isConstantReceiver(analysis, receiver, position)
        return workspace.receiverMembers(analysis, receiver, receiverType, position)
            .filter { it.kind != SymbolKind.Constructor && (constant || !it.requiresConstantReceiver) &&
                (!it.isFactoryMember() || workspace.factoryTypeReceiver(analysis, receiver, position)) }
            .map { symbol ->
                symbolCompletion(symbol).apply {
                    val line = analysis.line(position.line)
                    val end = escapedIdentifierRange(line, position.character)?.let { it.last + 1 } ?: position.character
                    val next = line.drop(end).dropWhile { it.isLetterOrDigit() || it == '_' }.firstOrNull { !it.isWhitespace() }
                    val hasArguments = next in setOf('(', '<', '{')
                    val firstPassenger = symbol.isStdlib && symbol.name == ContextBuiltins.FIRST_PASSENGER &&
                        ContextBuiltins.isType(receiverType) && symbol.parameters.size == 2
                    if (firstPassenger) {
                        insertTextFormat = InsertTextFormat.Snippet
                        if (!hasArguments) insertText += "({ slot -> \${1:false} }) { slot ->\n    \$0\n}"
                    } else if (symbol.kind in CALLABLE_SYMBOL_KINDS && !hasArguments && insertText != null) {
                        val generic = symbol.typeParameters.isNotEmpty() || symbol.parameters.any { it.isReadOnly && !it.hasDefault }
                        val arguments = if (symbol.parameters.any { !it.isReadOnly }) "\$0" else ""
                        insertTextFormat = InsertTextFormat.Snippet
                        insertText += if (generic) "<\${1}>($arguments)" else "($arguments)"
                    }
                }
            }
            .distinctBy { it.label to it.kind }
    }

    private fun visibleSymbolsForCompletion(analysis: MCFPPDocumentAnalysis, position: Position): List<MCFPPSymbol> {
        return analysis.symbols
            .filter { !it.topLevel }
            .filter { it.kind in setOf(SymbolKind.Variable, SymbolKind.Field, SymbolKind.Method, SymbolKind.Function, SymbolKind.Constructor, SymbolKind.EnumMember, SymbolKind.TypeParameter) }
            .filter { analysis.isScopeVisible(it.enclosingFunctionScopeId ?: it.enclosingTypeScopeId, position) }
            .filter { isBeforeOrEqual(it.range.start, position) }
            .sortedWith(compareByDescending<MCFPPSymbol> {
                (it.enclosingFunctionScopeId ?: it.enclosingTypeScopeId)?.let(analysis::scopeDepth) ?: 0
            }.thenByDescending { it.range.start.line }.thenByDescending { it.range.start.character })
            .distinctBy { it.name to it.kind }
    }

    private fun templateCompletions(
        analysis: MCFPPDocumentAnalysis, position: Position, context: Pair<top.mcfpp.language.TemplateLiterals, MCFPPTemplateLiterals>,
    ): List<CompletionItem>? {
        val (literals, schema) = context
        val offset = MCFPPTextChanges.positionToOffset(analysis.text, position)
        val literal = literals.at(offset) ?: return null
        val site = literals.keySite(literal, offset) ?: return null
        val types = literals.bestTypes(literal).takeIf { it.isNotEmpty() } ?: return null
        return literals.completions(literal, site).map { field ->
            val symbol = types.firstNotNullOfOrNull { schema.fields(it)?.firstOrNull { it.name == field.name() } }
            CompletionItem(field.name()).apply {
                kind = CompletionItemKind.Field
                detail = "${field.name()}: ${field.type()}" + if (field.hasDefault()) " (default)" else ""
                symbol?.documentation?.let {
                    documentation = Either.forRight(MarkupContent(MarkupKind.MARKDOWN, DocumentationMarkdown.render(it)))
                }
                insertTextFormat = if (site.hasColon()) InsertTextFormat.PlainText else InsertTextFormat.Snippet
                textEdit = Either.forLeft(TextEdit(Range(offsetToPosition(analysis.text, site.start()), offsetToPosition(analysis.text, site.end())),
                    field.name() + if (site.hasColon()) "" else ": \${1}"))
                sortText = "0${field.name()}"
            }
        }
    }

    private fun determineCompletionContext(analysis: MCFPPDocumentAnalysis, position: Position): CompletionContext {
        val line = analysis.line(position.line)
        val prefix = line.substring(0, position.character.coerceIn(0, line.length))
        val trimmed = prefix.trimEnd()
        val beforeIdentifier = prefix.replace(IDENTIFIER_SUFFIX, "")
        val offset = MCFPPTextChanges.positionToOffset(analysis.text, position)
        val before = analysis.text.substring(0, offset - (prefix.length - beforeIdentifier.length))
        if (top.mcfpp.language.CompletionScope.isCallableParameterType(before) ||
            top.mcfpp.language.CompletionScope.isTypeArgumentOrCast(before) ||
            '<' in before && MCFPPCallContextFinder.findCandidates(analysis.text, position).any { candidate ->
                candidate.argumentGroup == MCFPPArgumentGroup.READ_ONLY &&
                    workspace.calls.resolveCallableSymbols(analysis, candidate, position).any { symbol ->
                        val parameter = symbol.parameters.filter { it.isReadOnly }.getOrNull(candidate.activeParameter)
                        parameter?.typeName.equals("type", ignoreCase = true) ||
                            candidate.activeParameter < symbol.typeParameters.size
                    }
            }) {
            return CompletionContext.TYPE
        }
        if (CAST_TYPE_CONTEXT.containsMatchIn(trimmed)) {
            return CompletionContext.TYPE
        }
        if (DECLARED_TYPE_CONTEXT.containsMatchIn(trimmed)) {
            return CompletionContext.TYPE
        }
        return if (top.mcfpp.language.CompletionScope.isValuePosition(beforeIdentifier)) CompletionContext.VALUE
            else CompletionContext.DEFAULT
    }

    private fun declaredTypeReceiver(analysis: MCFPPDocumentAnalysis, position: Position): String? {
        val line = analysis.line(position.line)
        val prefix = line.take(position.character.coerceIn(0, line.length))
        val type = DECLARED_TYPE_CONTEXT.find(prefix)?.groupValues?.get(1) ?: return null
        return top.mcfpp.language.MemberExpressions.receiverBefore(type, type.lastIndexOf('.'))
    }

    private fun expectedValueTypes(
        analysis: MCFPPDocumentAnalysis, position: Position,
        literals: top.mcfpp.language.TemplateLiterals, context: CompletionContext,
    ): List<String> {
        val line = analysis.line(position.line)
        val column = escapedIdentifierRange(line, position.character)?.first
            ?: line.sourceIdentifierStart(position.character) ?: position.character
        val start = MCFPPTextChanges.positionToOffset(analysis.text, Position(position.line, column))
        val expected = literals.expectedValueTypes(start)
        if (expected.isNotEmpty() || context != CompletionContext.VALUE || analysis.parserDiagnostics.isEmpty() ||
            analysis.innermostFunctionScope(position) != null) return expected

        // A missing operand can cause ANTLR to discard the entire function body.
        val text = analysis.text.replaceRange(start, MCFPPTextChanges.positionToOffset(analysis.text, position), "null")
        val recovered = MCFPPDocumentIndex.analyze(analysis.uri, text, analysis.targetVersion)
        if (recovered.innermostFunctionScope(position) == null) return emptyList()
        return workspace.templateContext(recovered).first.expectedValueTypes(start)
    }

    private fun keywordCompletion(keyword: String): CompletionItem = CompletionItem(keyword).apply {
        kind = CompletionItemKind.Keyword
        detail = "keyword"
    }

    private fun typeCompletion(typeName: String): CompletionItem = CompletionItem(typeName).apply {
        kind = CompletionItemKind.Class
        detail = "builtin type"
    }

    private fun valueCompletion(value: String): CompletionItem = CompletionItem(value).apply {
        kind = CompletionItemKind.Value
        detail = "builtin value"
    }

    private fun globalCompletionItems(
        analysis: MCFPPDocumentAnalysis,
        ranking: MCFPPCompletionRanking,
        include: (MCFPPSymbol) -> Boolean = { true }
    ): List<CompletionItem> {
        return workspace.visibleGlobalSymbolsForDocument(analysis)
            .asSequence()
            .filter { it.topLevel && include(it) }
            .flatMap { symbol ->
                val namespace = symbol.namespaceName ?: workspace.namespaceForUri(symbol.uri)
                val matchingImports = analysis.imports.filter {
                    it.importedName == symbol.name && it.namespace == namespace
                }
                buildList {
                    matchingImports.mapNotNullTo(this) { imported ->
                        imported.alias?.let { alias -> ranking.symbol(symbolCompletion(symbol, alias), symbol) }
                    }
                    if (workspace.isAccessibleByOriginalName(analysis, symbol)) {
                        add(ranking.symbol(symbolCompletion(symbol), symbol))
                    }
                }.asSequence()
            }
            .toList()
    }

    private fun symbolCompletion(
        symbol: MCFPPSymbol,
        displayName: String = symbol.name
    ): CompletionItem = CompletionItem(displayName).apply {
        kind = symbol.toCompletionKind()
        if (IdentifierSyntax.isRepresentable(displayName)) insertText = if (symbol.isFactoryMember()) "new" else IdentifierSyntax.sourceSpelling(displayName)
        detail = if (symbol.kind in setOf(SymbolKind.Function, SymbolKind.Method, SymbolKind.Constructor)) {
            buildSignatureLabel(symbol, displayName)
        } else {
            symbol.typeName ?: symbol.detail ?: symbol.containerName
        }
        symbol.documentation?.takeIf { it.isNotBlank() }?.let {
            documentation = Either.forRight(MarkupContent(MarkupKind.MARKDOWN, DocumentationMarkdown.render(it)))
        }
    }

    private companion object {
        private val BUILTIN_RECEIVER_TYPES = top.mcfpp.language.EntityBuiltins.TYPES + ContextBuiltins.TYPES
        private val IDENTIFIER_SUFFIX = Regex("[A-Za-z_][A-Za-z0-9_]*$")
        private val CAST_TYPE_CONTEXT = Regex("(?:\\bas\\b|\\)\\s*:)\\s*[A-Za-z0-9_:.<>!?|&\\[\\]]*$")
        private val DECLARED_TYPE_CONTEXT = Regex("(?:\\b(?:var|const|external)\\s+[A-Za-z_][A-Za-z0-9_]*\\s*:|\\bfunc\\s+[A-Za-z_][A-Za-z0-9_]*\\s*(?:<[^>]*>\\s*)?\\([^)]*\\)\\s*:|[<(,]\\s*[A-Za-z_][A-Za-z0-9_]*\\s*:)\\s*([A-Za-z0-9_:.<>!?|&()\\[\\]\"' \\t-]*)$")
    }
}
