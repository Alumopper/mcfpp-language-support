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
import top.mcfpp.antlr.mcfppParser
import top.mcfpp.language.VersionPreprocessor
import top.mcfpp.syntax.SourcePositions

data class MCFPPImport(
    val namespace: String,
    val importedName: String,
    val alias: String?,
    val source: String? = null,
    val aliasRange: Range? = null,
    val range: Range? = null,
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
    val recoveryRanges: List<Range> = emptyList(),
    private val sourcePositions: SourcePositions? = null,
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
    internal val positions by lazy { sourcePositions ?: SourcePositions(analysisText) }

    internal fun scopeById(id: String?): MCFPPScopeRegion? = scopesById[id]

    fun withoutParseTree(): MCFPPDocumentAnalysis =
        if (compilationUnit == null && completionHeader == null) this else
            copy(compilationUnit = null, completionHeader = null, sourcePositions = null)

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

    fun analyze(
        uri: String, text: String, targetVersion: String = VersionPreprocessor.DEFAULT_VERSION,
        checkCurrent: (() -> Unit)? = null
    ): MCFPPDocumentAnalysis {
        val original = text.replace("\r\n", "\n")
        val preprocessed = try {
            VersionPreprocessor.preprocessEditor(original, targetVersion)
        } catch (error: VersionPreprocessor.Error) {
            VersionPreprocessor.EditorResult(VersionPreprocessor.Result(original, emptyList(), emptyList()), listOf(error))
        }
        val active = preprocessed.source()
        val semantic = MCFPPParserSemanticExtractor.extractNormalized(uri, active.text(), checkCurrent)
        val positions = semantic.sourcePositions ?: SourcePositions(active.text())
        val errors = if (preprocessed.errors().isEmpty()) emptyList() else {
            val lines = original.lines()
            preprocessed.errors().map { error ->
                val line = (error.line - 1).coerceIn(lines.indices)
                val content = lines[line]
                val start = content.indexOf('#').coerceAtLeast(0)
                Diagnostic(Range(Position(line, start), Position(line, content.length)), error.message,
                    DiagnosticSeverity.Error, "mcfpp").apply { setCode("mcfpp.version-directive") }
            }
        }
        return MCFPPDocumentAnalysis(
            uri = uri, text = original,
            namespaceName = semantic.compilationUnit?.namespaceDeclaration()?.namespacePath()?.text,
            imports = parsedImports(semantic.compilationUnit, positions),
            symbols = semantic.symbols, variables = semantic.variables, typeMembers = semantic.typeMembers,
            topLevelSymbols = semantic.topLevelSymbols, referencesByName = semantic.referencesByName,
            declarationsByName = semantic.symbols.groupBy { it.name },
            referenceOccurrencesByName = semantic.referenceOccurrencesByName, scopeRegions = semantic.scopeRegions,
            parserDiagnostics = errors + semantic.diagnostics, analysisText = active.text(), targetVersion = targetVersion,
            versionDirectives = active.directives().map { positions.range(SourcePositions.Span(it.start(), it.end())) },
            compilationUnit = semantic.compilationUnit, commandText = semantic.commandText,
            recoveryRanges = semantic.recoveryRanges, sourcePositions = positions
        )
    }

    private fun parsedImports(unit: mcfppParser.CompilationUnitContext?, positions: SourcePositions): List<MCFPPImport> =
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
            val range = alias?.let { positions.range(positions.span(it)) }
            MCFPPImport(namespace, name, alias?.text?.let(IdentifierSyntax::canonicalName),
                source?.let(IdentifierSyntax::canonicalName), range, declaration.stop?.let {
                    val start = positions.span(declaration.start).start()
                    positions.range(SourcePositions.Span(start, positions.span(it).end()))
                })
        }
}
