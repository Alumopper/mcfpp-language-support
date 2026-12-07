package top.mcfpp.lsp

import top.mcfpp.syntax.IdentifierSyntax

import org.eclipse.lsp4j.CompletionItemKind
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.SymbolKind
import org.eclipse.lsp4j.WorkspaceSymbol
import org.eclipse.lsp4j.jsonrpc.messages.Either
import top.mcfpp.antlr.mcfppLexer
import top.mcfpp.antlr.mcfppParser
import top.mcfpp.language.VersionPreprocessor

private enum class ContainerKind {
    TYPE,
    FUNCTION,
    BLOCK
}

private data class ContainerFrame(
    val name: String,
    val kind: ContainerKind
)

private data class PendingContainer(
    val name: String,
    val kind: ContainerKind
)

private data class MergedSymbolKey(
    val name: String,
    val kind: SymbolKind,
    val line: Int,
    val character: Int,
    val containerName: String?,
    val receiverType: String?,
    val parameters: List<MCFPPFunctionParameter>
)

private data class TopLevelSymbolKey(val name: String, val kind: SymbolKind, val line: Int, val character: Int)

data class MCFPPImport(
    val namespace: String,
    val importedName: String,
    val alias: String?,
    val source: String? = null,
    val aliasRange: Range? = null
)

data class MCFPPFunctionParameter(
    val name: String?,
    val typeName: String,
    val hasDefault: Boolean = false,
    val defaultValue: String? = null,
    val isReadOnly: Boolean = false,
    val macroMode: top.mcfpp.library.model.MacroParameterMode? = null,
    val macroCallbackParameters: List<MCFPPFunctionParameter> = emptyList(),
    val acceptsFunctionValues: Boolean = false,
    val resourceKind: String? = null,
) {
    fun label(): String = buildString {
        resourceKind?.let { append("@Resource(\"").append(it).append("\") ") }
        when (macroMode) {
            top.mcfpp.library.model.MacroParameterMode.REF -> append("ref ")
            top.mcfpp.library.model.MacroParameterMode.CONST -> append("const ")
            top.mcfpp.library.model.MacroParameterMode.INLINE -> if (!acceptsFunctionValues) append("inline ") else Unit
            else -> Unit
        }
        if (isReadOnly && name != null && typeName.equals("type", ignoreCase = true)) {
            append(name)
        } else {
            if (name != null) {
                append(name)
                append(": ")
            }
            append(typeName)
        }
        if (hasDefault) {
            append(" = ")
            append(defaultValue ?: "...")
        }
    }
}

enum class MCFPPAccessModifier {
    PUBLIC,
    PROTECTED,
    PRIVATE
}

data class MCFPPFunctionValue(
    val parameters: List<MCFPPFunctionParameter>,
    val returnType: String?,
    val contextTypes: List<String> = emptyList()
) {
    fun typeName(): String? = returnType?.let { result ->
        if (parameters.any { it.typeName == "?" }) null
        else (if (contextTypes.isEmpty()) "" else contextTypes.joinToString(",", "context(", ") ")) +
            parameters.joinToString(",", "(", ")->$result") { it.typeName }
    }
}

data class MCFPPSymbol(
    val uri: String,
    val name: String,
    val kind: SymbolKind,
    val range: Range,
    val fullRange: Range = range,
    val detail: String? = null,
    val containerName: String? = null,
    val typeName: String? = null,
    val receiverType: String? = null,
    val topLevel: Boolean = false,
    val enclosingTypeScopeId: String? = null,
    val enclosingFunctionScopeId: String? = null,
    val superTypes: List<String> = emptyList(),
    val documentation: String? = null,
    val namespaceName: String? = null,
    val isExternal: Boolean = false,
    val isStdlib: Boolean = false,
    val parameters: List<MCFPPFunctionParameter> = emptyList(),
    val isParameter: Boolean = false,
    val isReadOnly: Boolean = false,
    val isStatic: Boolean = false,
    val accessModifier: MCFPPAccessModifier = MCFPPAccessModifier.PUBLIC,
    val isSynthetic: Boolean = false,
    val initializer: String? = null,
    val functionValue: MCFPPFunctionValue? = null,
    val contextParameters: List<MCFPPFunctionParameter> = emptyList(),
    val isContextProvider: Boolean = false,
    val isEntityTemplate: Boolean = false,
    val isEntityMember: Boolean = false,
    val isDataTemplate: Boolean = false,
    val isAbstract: Boolean = false,
    val isNative: Boolean = false,
    val isMacro: Boolean = false,
    val initializerStart: Position? = null,
    val isRuntimeValue: Boolean = false,
    val requiresConstantReceiver: Boolean = false,
    val compoundNbtOperands: Boolean = false,
    val validateInlineCallbacks: Boolean = false,
    val callbackRequiresValue: Boolean = false,
    val inferTypesFromArguments: Map<String, Int> = emptyMap(),
    val nativeImplementation: Location? = null,
    val typeParameters: List<String> = emptyList(),
    val isAddressable: Boolean = true,
    val enumDataType: String? = null,
    val typePredicate: MCFPPTypePredicate? = null,
    val predicateComparison: MCFPPPredicateComparison? = null,
    val isFinal: Boolean = false,
    val hasProvisionalCallbackType: Boolean = false,
) {
    val selectionRange: Range = range

    fun location(): Location = Location(uri, selectionRange)

    fun toWorkspaceSymbol(): WorkspaceSymbol = WorkspaceSymbol(
        name,
        kind,
        Either.forLeft(location()),
        containerName
    )

    fun toCompletionKind(): CompletionItemKind = when (kind) {
        SymbolKind.Class -> CompletionItemKind.Class
        SymbolKind.Enum -> CompletionItemKind.Enum
        SymbolKind.EnumMember -> CompletionItemKind.EnumMember
        SymbolKind.Method,
        SymbolKind.Function,
        SymbolKind.Constructor -> CompletionItemKind.Function
        SymbolKind.Field,
        SymbolKind.Property -> CompletionItemKind.Field
        SymbolKind.Variable -> CompletionItemKind.Variable
        SymbolKind.Namespace,
        SymbolKind.Module -> CompletionItemKind.Module
        SymbolKind.TypeParameter -> CompletionItemKind.TypeParameter
        else -> CompletionItemKind.Text
    }
}

data class MCFPPDocumentAnalysis(
    val uri: String,
    val text: String,
    val namespaceName: String?,
    val imports: List<MCFPPImport>,
    val symbols: List<MCFPPSymbol>,
    val variables: Map<String, String?>,
    val typeMembers: Map<String, List<MCFPPSymbol>>,
    val topLevelSymbols: List<MCFPPSymbol>,
    val referencesByName: Map<String, List<Range>> = emptyMap(),
    val declarationsByName: Map<String, List<MCFPPSymbol>> = emptyMap(),
    val referenceOccurrencesByName: Map<String, List<MCFPPReferenceOccurrence>> = emptyMap(),
    val scopeRegions: List<MCFPPScopeRegion> = emptyList(),
    val parserDiagnostics: List<Diagnostic> = emptyList(),
    val analysisText: String = text,
    val targetVersion: String = VersionPreprocessor.DEFAULT_VERSION,
    val versionDirectives: List<Range> = emptyList(),
    val compilationUnit: mcfppParser.CompilationUnitContext? = null,
    val commandText: Map<Int, List<Range>> = emptyMap(),
    val isCompletionFragment: Boolean = false,
    val completionHeader: mcfppParser.CompilationUnitContext? = null,
    internal val physicalFile: java.nio.file.Path? = runCatching {
        val path = java.nio.file.Path.of(java.net.URI.create(uri)).normalize()
        runCatching { path.toRealPath() }.getOrDefault(path)
    }.getOrNull(),
) {
    private val lines: List<String> = text.split("\n")
    private val scopesById: Map<String, MCFPPScopeRegion> = scopeRegions.associateBy { it.id }
    internal val lambdasWithInferredParameters by lazy { collectUntypedLambdas(compilationUnit) }
    internal val callbackArgumentSites by lazy { indexCallbackArguments(this) }
    internal val parametersByScope by lazy { symbols.filter { it.isParameter }.groupBy { it.enclosingFunctionScopeId } }

    internal fun scopeById(id: String?): MCFPPScopeRegion? = scopesById[id]

    fun withoutParseTree(): MCFPPDocumentAnalysis =
        if (compilationUnit == null && completionHeader == null) this else copy(compilationUnit = null, completionHeader = null)

    fun line(line: Int): String = lines.getOrElse(line) { "" }

    fun wordAt(position: Position): String? {
        val range = wordRange(position) ?: return null
        return IdentifierSyntax.canonicalName(line(position.line).substring(range.start.character, range.end.character))
    }

    fun wordRange(position: Position): Range? {
        val line = line(position.line)
        if (line.isEmpty()) {
            return null
        }

        val index = position.character.coerceIn(0, line.length)
        escapedIdentifierRange(line, index)?.let { return Range(Position(position.line, it.first), Position(position.line, it.last + 1)) }
        val candidateIndex = when {
            index < line.length && isWordChar(line[index]) -> index
            index > 0 && isWordChar(line[index - 1]) -> index - 1
            else -> return null
        }

        var start = candidateIndex
        while (start > 0 && isWordChar(line[start - 1])) {
            start--
        }

        var end = candidateIndex
        while (end < line.length && isWordChar(line[end])) {
            end++
        }

        return Range(Position(position.line, start), Position(position.line, end))
    }

    fun receiverBefore(position: Position): String? {
        val escaped = escapedIdentifierRange(line(position.line), position.character)
        val edge = escaped?.let { Position(position.line, it.first) } ?: position
        var separator = MCFPPTextChanges.positionToOffset(text, edge) - 1
        while (separator >= 0 && text[separator].isWhitespace() && text[separator] != '\n') separator--
        while (separator >= 0 && isWordChar(text[separator])) separator--
        while (separator >= 0 && text[separator].isWhitespace() && text[separator] != '\n') separator--
        return top.mcfpp.language.MemberExpressions.receiverBefore(text, separator)
    }

    private fun isWordChar(char: Char): Boolean = char.isLetterOrDigit() || char == '_'

    fun innermostFunctionScope(position: Position): MCFPPScopeRegion? = innermostScope(position, MCFPPScopeKind.FUNCTION)

    fun innermostTypeScope(position: Position): MCFPPScopeRegion? = innermostScope(position, MCFPPScopeKind.TYPE)

    fun innermostBlockScope(position: Position): MCFPPScopeRegion? = innermostScope(position, MCFPPScopeKind.BLOCK)

    fun isScopeVisible(scopeId: String?, position: Position): Boolean {
        if (scopeId == null) {
            return true
        }
        val functionScope = innermostFunctionScope(position)
        val typeScope = innermostTypeScope(position)
        val blockScope = innermostBlockScope(position)
        return when {
            blockScope != null && isScopeInChain(blockScope.id, scopeId) -> true
            functionScope != null && isScopeInChain(functionScope.id, scopeId) -> true
            typeScope != null && isScopeInChain(typeScope.id, scopeId) -> true
            else -> false
        }
    }

    private fun innermostScope(position: Position, kind: MCFPPScopeKind): MCFPPScopeRegion? {
        return scopeRegions
            .filter { it.kind == kind && containsPosition(it.range, position) }
            .maxWithOrNull(compareBy<MCFPPScopeRegion>({ scopeDepth(it.id) }, { it.range.start.line }, { it.range.start.character }))
    }

    private fun isScopeInChain(startScopeId: String, targetScopeId: String): Boolean {
        var current: String? = startScopeId
        while (current != null) {
            if (current == targetScopeId) {
                return true
            }
            current = scopesById[current]?.parentScopeId
        }
        return false
    }

    fun scopeDepth(scopeId: String): Int {
        var current: String? = scopeId
        var depth = 0
        while (current != null) {
            depth += 1
            current = scopesById[current]?.parentScopeId
        }
        return depth
    }

    private fun containsPosition(range: Range, position: Position): Boolean {
        val startsBeforeOrAt = range.start.line < position.line || (range.start.line == position.line && range.start.character <= position.character)
        val endsAfterOrAt = range.end.line > position.line || (range.end.line == position.line && range.end.character >= position.character)
        return startsBeforeOrAt && endsAfterOrAt
    }

}

object MCFPPDocumentIndex {
    val keywords: List<String> = listOf(
        "namespace", "import", "typealias", "data", "entity", "object", "enum", "func",
        "new", "constructor", "if", "else", "while", "for", "do", "try", "store", "context",
        "return", "break", "continue", "inline", "const", "override", "abstract",
        "native", "external", "public", "protected", "private", "impl", "extends", "operator",
        "global", "var", "get", "set", "from", "as"
    )

    val builtinTypes: List<String> = listOf(
        "int", "long", "byte", "short", "float", "double", "bool", "string", "text", "selector",
        "entity", "nbt", "any", "void", "list", "map", "dict", "Type", "ByteArray", "IntArray",
        "LongArray", "ScoreRef", "NBTRef", "NBTView", "UUID", "EntityRef"
    ) + top.mcfpp.language.EntityBuiltins.TYPES + top.mcfpp.language.ContextBuiltins.TYPES

    val builtinValues: List<String> = listOf("true", "false", "null", "this", "super")
    val referenceFactories: List<String> = listOf("scoreRef", "nbtStorageRef", "nbtEntityRef", "nbtBlockRef")

    fun isReferenceType(name: String): Boolean = name.substringBefore('<').substringAfterLast(':').trim() in setOf("ScoreRef", "NBTRef")

    fun referenceFactoryType(expression: String): String? {
        val trimmed = expression.trim()
        // Factory inference applies only to the complete call, not its member chain.
        top.mcfpp.language.NbtBuiltins.referenceFactoryType(trimmed)?.let { return it }
        if (!top.mcfpp.language.MemberExpressions.endsAtCall(trimmed, trimmed.indexOf('('))) return null
        return top.mcfpp.language.EntityBuiltins.factoryType(trimmed)
    }

    private val namespacePattern = Regex("^\\s*namespace\\s+([A-Za-z_][A-Za-z0-9_]*(?:\\.[A-Za-z_][A-Za-z0-9_]*)*)")
    private val typeAliasPattern = Regex("^\\s*typealias\\s+(.+?)\\s+as\\s+([A-Za-z_][A-Za-z0-9_]*)")
    private val dataPattern = Regex("^\\s*(?:(?:final|abstract)\\s+)?(?:object\\s+)?(?:data|entity)\\s+([A-Za-z_][A-Za-z0-9_]*)\\b")
    private val enumPattern = Regex("^\\s*enum\\s+([A-Za-z_][A-Za-z0-9_]*)\\b")
    private val functionPattern = Regex("^\\s*(?:entity\\s+)?(?:inline\\s+|const\\s+)?func\\s+(?:([A-Za-z_][A-Za-z0-9_<>!?|:&\\[\\]]*)\\s*\\.\\s*)?([A-Za-z_][A-Za-z0-9_]*)\\s*(?:<[^>]*>\\s*)?\\(")
    private val constructorPattern = Regex("^\\s*(?:constructor|new)\\s*\\(")
    private val variablePattern = Regex("^\\s*(?:var|const|external|import\\s+var)\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*(?::\\s*([^=;]+?))?(?:\\s*=.*)?;?$")
    private val memberFieldPattern = Regex("^\\s*(?:(?:public|protected|private)\\s+)?(?:entity\\s+)?(?:var|const)\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*(?::\\s*([^={;]+?))?(?:\\s*(?:=|\\{|;|$))")
    private val enumMemberPattern = Regex("^\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*(?:=|,|$)")
    private val entityTemplatePattern = Regex("^\\s*(?:(?:final|abstract)\\s+)?entity\\b")
    private val entityFunctionPattern = Regex("^\\s*entity\\b")
    private val entityMemberPattern = Regex("^\\s*(?:(?:public|protected|private)\\s+)?entity\\b")

    fun analyze(
        uri: String, text: String, targetVersion: String = VersionPreprocessor.DEFAULT_VERSION,
        checkCurrent: (() -> Unit)? = null
    ): MCFPPDocumentAnalysis {
        val symbols = mutableListOf<MCFPPSymbol>()
        val variables = linkedMapOf<String, String?>()
        val typeMembers = linkedMapOf<String, MutableList<MCFPPSymbol>>()
        val topLevelSymbols = mutableListOf<MCFPPSymbol>()
        val originalText = text.replace("\r\n", "\n")
        val preprocessorDiagnostics = mutableListOf<Diagnostic>()
        val preprocessed = try {
            VersionPreprocessor.preprocess(originalText, targetVersion)
        } catch (error: VersionPreprocessor.Error) {
            val line = (error.line - 1).coerceAtLeast(0)
            val content = originalText.split('\n').getOrElse(line) { "" }
            val start = content.indexOf('#').coerceAtLeast(0)
            preprocessorDiagnostics += Diagnostic(
                Range(Position(line, start), Position(line, content.length.coerceAtLeast(start + 1))),
                error.message, DiagnosticSeverity.Error, "mcfpp"
            )
            VersionPreprocessor.Result(originalText, emptyList(), emptyList())
        }
        val normalizedText = preprocessed.text()
        val lines = normalizedText.split("\n")
        val containers = ArrayDeque<ContainerFrame>()

        var namespaceName: String? = null
        var pendingContainer: PendingContainer? = null

        lines.forEachIndexed { lineIndex, rawLine ->
            var line = rawLine

            line = stripInlineComment(line)
            if (line.isBlank()) {
                pendingContainer = updateContainerStack(line, containers, pendingContainer)
                return@forEachIndexed
            }

            val currentType = containers.lastOrNull { it.kind == ContainerKind.TYPE }?.name
            val currentFunction = containers.lastOrNull { it.kind == ContainerKind.FUNCTION }?.name
            val effectiveContainer = currentFunction ?: currentType

            namespacePattern.find(line)?.let { match ->
                val name = match.groupValues[1]
                namespaceName = name
                val symbol = createSymbol(uri, lineIndex, normalizedText, line, name, SymbolKind.Namespace, name, null, null, true, name)
                symbols += symbol
                topLevelSymbols += symbol
            }

            typeAliasPattern.find(line)?.let { match ->
                val target = match.groupValues[2]
                val detail = match.groupValues[1].trim()
                val symbol = createSymbol(uri, lineIndex, normalizedText, line, target, SymbolKind.TypeParameter, detail, null, detail, true, namespaceName)
                symbols += symbol
                topLevelSymbols += symbol
            }

            val typeMatch = dataPattern.find(line) ?: enumPattern.find(line)
            if (typeMatch != null) {
                val name = typeMatch.groupValues[1]
                val kind = when {
                    line.contains("enum") -> SymbolKind.Enum
                    else -> SymbolKind.Class
                }
                val entityTemplate = entityTemplatePattern.containsMatchIn(line)
                val symbol = createSymbol(uri, lineIndex, normalizedText, line, name, kind, null, null, name, true, namespaceName)
                    .copy(isEntityTemplate = entityTemplate)
                symbols += symbol
                topLevelSymbols += symbol
                if (line.contains("{")) {
                    pendingContainer = PendingContainer(name, ContainerKind.TYPE)
                }
            }

            functionPattern.find(line)?.let { match ->
                val receiver = match.groups[1]?.value?.trim().takeIf { !it.isNullOrBlank() }
                val name = match.groups[2]?.value ?: return@let
                val kind = if (currentType != null || receiver != null) SymbolKind.Method else SymbolKind.Function
                val symbol = createSymbol(uri, lineIndex, normalizedText, line, name, kind, null, currentType, null, currentType == null, namespaceName)
                    .copy(receiverType = receiver, isEntityMember = entityFunctionPattern.containsMatchIn(line))
                symbols += symbol
                if (symbol.topLevel) {
                    topLevelSymbols += symbol
                }
                val memberOwner = receiver ?: currentType
                if (memberOwner != null && currentFunction == null) {
                    typeMembers.getOrPut(memberOwner) { mutableListOf() } += symbol
                }
                if (line.contains("{")) {
                    pendingContainer = PendingContainer(name, ContainerKind.FUNCTION)
                }
            }

            if (constructorPattern.containsMatchIn(line) && currentType != null) {
                val symbol = createSymbol(uri, lineIndex, normalizedText, line, currentType, SymbolKind.Constructor, null, currentType, currentType, false, namespaceName)
                symbols += symbol
                typeMembers.getOrPut(currentType) { mutableListOf() } += symbol
                if (line.contains("{")) {
                    pendingContainer = PendingContainer(currentType, ContainerKind.FUNCTION)
                }
            }

            val variableMatch = when {
                currentType != null && currentFunction == null -> memberFieldPattern.find(line)
                else -> variablePattern.find(line)
            }
            variableMatch?.let { match ->
                val name = match.groupValues[1]
                if (name !in keywords) {
                    val typeName = match.groups[2]?.value?.trim()?.takeIf { it.isNotBlank() }
                    variables[name] = typeName
                    val kind = if (currentType != null && currentFunction == null) SymbolKind.Field else SymbolKind.Variable
                    val symbol = createSymbol(uri, lineIndex, normalizedText, line, name, kind, typeName, effectiveContainer, typeName,
                        currentType == null && currentFunction == null, namespaceName)
                        .copy(isEntityMember = entityMemberPattern.containsMatchIn(line))
                    symbols += symbol
                    if (symbol.topLevel) {
                        topLevelSymbols += symbol
                    }
                    if (currentType != null && currentFunction == null) {
                        typeMembers.getOrPut(currentType) { mutableListOf() } += symbol
                    }
                }
            }

            if (currentType != null && currentFunction == null && containers.lastOrNull()?.name == currentType && containers.lastOrNull()?.kind == ContainerKind.TYPE) {
                if (enumMemberPattern.matches(line.trim()) && !line.contains("func") && !line.contains("var") && !line.contains("data")) {
                    val memberName = enumMemberPattern.find(line.trim())?.groupValues?.get(1)
                    if (!memberName.isNullOrBlank()) {
                        val symbol = createSymbol(uri, lineIndex, normalizedText, line, memberName, SymbolKind.EnumMember, null, currentType, currentType, false, namespaceName)
                        symbols += symbol
                        typeMembers.getOrPut(currentType) { mutableListOf() } += symbol
                    }
                }
            }

            pendingContainer = updateContainerStack(line, containers, pendingContainer)
        }

        val parserSemantic = MCFPPParserSemanticExtractor.extractNormalized(uri, normalizedText, checkCurrent)
        val parserErrorsByLine = parserSemantic.diagnostics.mapTo(mutableSetOf()) { it.range.start.line }
        fun returnTypeFallback(symbol: MCFPPSymbol): MCFPPSymbol {
            if (symbol.kind !in setOf(SymbolKind.Function, SymbolKind.Method) || symbol.typeName != null ||
                symbol.range.start.line !in parserErrorsByLine) return symbol
            val line = lines.getOrElse(symbol.range.start.line) { return symbol }
            val returnType = extractReturnType(line) ?: return symbol
            return symbol.copy(detail = returnType, typeName = returnType)
        }
        val parserSymbols = parserSemantic.symbols.map(::returnTypeFallback)
        val parserSymbolsByDeclaration = parserSymbols.associateBy(::semanticDeclarationKey)
        val parserDeclarationKeys = parserSymbolsByDeclaration.keys
        val fallbackSymbols = symbols
            .filterNot { semanticDeclarationKey(it) in parserDeclarationKeys }
            .mapNotNull { symbol ->
                if (symbol.kind != SymbolKind.Variable || symbol.topLevel) return@mapNotNull symbol
                val scope = parserSemantic.scopeRegions
                    .filter { it.kind == MCFPPScopeKind.BLOCK && containsPosition(it.range, symbol.range.start) }
                    .maxWithOrNull(compareBy({ it.range.start.line }, { it.range.start.character }))
                    ?: return@mapNotNull null
                symbol.copy(enclosingFunctionScopeId = scope.id)
            }
            .map(::returnTypeFallback)
        fun useParserFallback(symbol: MCFPPSymbol): MCFPPSymbol =
            parserSymbolsByDeclaration[semanticDeclarationKey(symbol)] ?: symbol
        val mergedSymbols = (parserSymbols + fallbackSymbols)
            .distinctBy(::mergedSymbolKey)
        val mergedVariables = linkedMapOf<String, String?>().apply {
            putAll(variables)
            parserSemantic.variables.forEach { (name, typeName) ->
                this[name] = typeName ?: this[name]
            }
        }
        val mergedTypeMembers = linkedMapOf<String, List<MCFPPSymbol>>()
        (typeMembers.keys + parserSemantic.typeMembers.keys).forEach { owner ->
            mergedTypeMembers[owner] = (
                parserSemantic.typeMembers[owner].orEmpty().map(::useParserFallback) +
                    typeMembers[owner].orEmpty().filterNot { semanticDeclarationKey(it) in parserDeclarationKeys }
                )
                .distinctBy(::mergedSymbolKey)
        }
        val mergedTopLevelSymbols = (
            parserSemantic.topLevelSymbols.map(::useParserFallback) +
                topLevelSymbols.filterNot { semanticDeclarationKey(it) in parserDeclarationKeys }
            )
            .distinctBy { TopLevelSymbolKey(it.name, it.kind, it.range.start.line, it.range.start.character) }
        return MCFPPDocumentAnalysis(
            uri = uri,
            text = originalText,
            namespaceName = parserSemantic.compilationUnit?.namespaceDeclaration()?.namespacePath()?.text ?: namespaceName,
            imports = parsedImports(parserSemantic.compilationUnit),
            symbols = mergedSymbols,
            variables = mergedVariables,
            typeMembers = mergedTypeMembers,
            topLevelSymbols = mergedTopLevelSymbols,
            referencesByName = parserSemantic.referencesByName,
            declarationsByName = mergedSymbols.groupBy { it.name },
            referenceOccurrencesByName = parserSemantic.referenceOccurrencesByName,
            scopeRegions = parserSemantic.scopeRegions,
            parserDiagnostics = preprocessorDiagnostics + parserSemantic.diagnostics,
            analysisText = normalizedText,
            targetVersion = targetVersion,
            versionDirectives = preprocessed.directives().map { directive ->
                Range(offsetToPosition(originalText, directive.start()), offsetToPosition(originalText, directive.end()))
            },
            compilationUnit = parserSemantic.compilationUnit,
            commandText = parserSemantic.commandText
        )
    }

    private fun parsedImports(unit: mcfppParser.CompilationUnitContext?): List<MCFPPImport> =
        unit?.importDeclaration().orEmpty().mapNotNull { declaration ->
            val item = declaration.importType() ?: return@mapNotNull null
            val namespace = item.namespacePath()?.text ?: return@mapNotNull null
            val name = if (item.MULT() != null) "*" else {
                val first = item.Identifier() ?: item.MAP() ?: return@mapNotNull null
                (listOf(first) + item.nestedClassName().mapNotNull { it.Identifier() })
                    .joinToString(".") { IdentifierSyntax.canonicalName(it.text) }
            }
            val alias = declaration.Identifier(0)?.symbol?.takeIf { declaration.AS() != null && it.startIndex >= 0 }
            val source = declaration.Identifier(if (declaration.AS() == null) 0 else 1)?.symbol
                ?.takeIf { declaration.FROM() != null && it.startIndex >= 0 }?.text
            val range = alias?.let {
                val start = Position(it.line - 1, it.charPositionInLine)
                Range(start, Position(start.line, start.character + it.text.length))
            }
            MCFPPImport(namespace, name, alias?.text?.let(IdentifierSyntax::canonicalName),
                source?.let(IdentifierSyntax::canonicalName), range)
        }

    private fun semanticDeclarationKey(symbol: MCFPPSymbol): String = listOf(
        symbol.name,
        symbol.kind.name,
        symbol.range.start.line,
        symbol.containerName.orEmpty(),
        symbol.receiverType.orEmpty()
    ).joinToString("|")

    private fun mergedSymbolKey(symbol: MCFPPSymbol) = MergedSymbolKey(
        symbol.name, symbol.kind, symbol.range.start.line, symbol.range.start.character,
        symbol.containerName, symbol.receiverType, symbol.parameters
    )

    private fun offsetToPosition(text: String, offset: Int): Position {
        val line = text.take(offset).count { it == '\n' }
        val previousNewline = text.lastIndexOf('\n', (offset - 1).coerceAtLeast(0))
        return Position(line, offset - previousNewline - 1)
    }

    private fun updateContainerStack(
        line: String,
        containers: ArrayDeque<ContainerFrame>,
        pendingContainer: PendingContainer?
    ): PendingContainer? {
        val opens = line.count { it == '{' }
        val closes = line.count { it == '}' }
        var nextPending = pendingContainer

        if (opens > 0) {
            if (nextPending != null) {
                containers.addLast(ContainerFrame(nextPending.name, nextPending.kind))
                repeat(opens - 1) {
                    containers.addLast(ContainerFrame("<block>", ContainerKind.BLOCK))
                }
                nextPending = null
            } else {
                repeat(opens) {
                    containers.addLast(ContainerFrame("<block>", ContainerKind.BLOCK))
                }
            }
        }

        repeat(closes) {
            if (containers.isNotEmpty()) {
                containers.removeLast()
            }
        }

        return nextPending
    }

    private fun createSymbol(
        uri: String,
        lineIndex: Int,
        text: String,
        line: String,
        name: String,
        kind: SymbolKind,
        detail: String?,
        containerName: String?,
        typeName: String?,
        topLevel: Boolean,
        namespaceName: String?
    ): MCFPPSymbol {
        val start = line.indexOf(name).coerceAtLeast(0)
        val range = Range(Position(lineIndex, start), Position(lineIndex, start + name.length))
        return MCFPPSymbol(
            uri = uri,
            name = name,
            kind = kind,
            range = range,
            detail = detail,
            containerName = containerName,
            typeName = typeName,
            topLevel = topLevel,
            documentation = MCFPPDocumentation.findDocumentationBefore(text, lineIndex),
            namespaceName = namespaceName
        )
    }

    private fun extractReturnType(line: String): String? {
        val lexer = mcfppLexer(org.antlr.v4.runtime.CharStreams.fromString(line)).apply { removeErrorListeners() }
        val parser = mcfppParser(org.antlr.v4.runtime.CommonTokenStream(lexer)).apply { removeErrorListeners() }
        val function = parser.functionDeclarationPart()
        return if (function.typePredicate() != null) "bool" else function.functionReturnType()?.text
    }

    private fun stripInlineComment(line: String): String {
        if (line.trimStart().startsWith("/") && !line.trimStart().startsWith("//")) {
            return line
        }

        var inSingle = false
        var inDouble = false
        for (index in line.indices) {
            val char = line[index]
            val escaped = index > 0 && line[index - 1] == '\\'
            when {
                char == '\'' && !escaped && !inDouble -> inSingle = !inSingle
                char == '"' && !escaped && !inSingle -> inDouble = !inDouble
                line.startsWith("//", index) && !inSingle && !inDouble -> return line.substring(0, index)
            }
        }
        return line
    }
}
