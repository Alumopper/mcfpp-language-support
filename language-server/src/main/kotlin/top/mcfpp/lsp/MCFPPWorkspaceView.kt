package top.mcfpp.lsp

import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.SymbolKind
import top.mcfpp.language.ProjectConfiguration
import java.util.concurrent.ConcurrentHashMap

private data class MacroSignatureKey(
    val namespace: String?,
    val name: String,
    val receiver: String?,
    val typeParameters: List<String>,
    val parameters: List<String>,
)

private fun macroSignatureKey(symbol: MCFPPSymbol) = MacroSignatureKey(
    symbol.namespaceName, symbol.name, symbol.receiverType,
    symbol.typeParameters,
    symbol.parameters.filterNot { it.isReadOnly }.map { it.typeName.filterNot(Char::isWhitespace) },
)

private fun MCFPPSymbol.withMacroMetadata(macro: MCFPPSymbol) = copy(
    isMacro = true,
    nativeImplementation = macro.nativeImplementation ?: nativeImplementation,
    documentation = documentation?.takeUnless(String::isBlank) ?: macro.documentation,
    typeParameters = macro.typeParameters.ifEmpty { typeParameters },
    parameters = if (parameters.size == macro.parameters.size) parameters.zip(macro.parameters).map { (source, metadata) ->
        source.copy(macroMode = metadata.macroMode ?: source.macroMode,
            resourceKind = source.resourceKind ?: metadata.resourceKind,
            macroCallbackParameters = metadata.macroCallbackParameters.ifEmpty { source.macroCallbackParameters })
    } else parameters,
)

internal class MCFPPWorkspaceView(
    private val projectIndex: MCFPPProjectIndex,
    private val openAnalyses: () -> Map<String, MCFPPDocumentAnalysis>
) {
    val calls = MCFPPCallQueries(this)
    val resources = MCFPPResourceQueries(this, projectIndex)
    val annotations = MCFPPAnnotationQueries(this, projectIndex)

    fun namespaceForUri(uri: String): String? = projectIndex.namespaceForUri(uri)
    fun projectForUri(uri: String): MCFPPProjectConfig? = projectIndex.sourceProject(uri)
    class SymbolCaches {
        @Volatile var workspace: List<MCFPPSymbol>? = null
        @Volatile private var macroSignatures: Map<MacroSignatureKey, MCFPPSymbol>? = null
        private val enumOwners by lazy { workspace.orEmpty().filter { it.kind == SymbolKind.Enum }.groupBy { it.name } }
        private val enumMembersByName by lazy { workspace.orEmpty().filter { it.kind == SymbolKind.EnumMember }.groupBy { it.name } }
        private val enumMembersByOwner by lazy {
            enumMembersByName.values.flatten().groupBy { Triple(it.uri, it.namespaceName, it.containerName) }
        }
        private val documents = ConcurrentHashMap<String, DocumentCaches>()
        private val completionFragments = ConcurrentHashMap<String, DocumentCaches>()
        val projectDeclarations = ConcurrentHashMap<MCFPPProjectConfig, List<MCFPPSymbol>>()
        val resourceFunctions = ConcurrentHashMap<MCFPPProjectConfig, Map<String, List<org.eclipse.lsp4j.Location>>>()

        fun forDocument(analysis: MCFPPDocumentAnalysis): DocumentCaches =
            (if (analysis.isCompletionFragment) completionFragments else documents).compute(analysis.uri) { _, cached ->
                cached?.takeIf { it.analysis === analysis } ?: DocumentCaches(analysis)
            }!!

        fun evictDocument(uri: String) {
            documents.remove(uri)
            completionFragments.remove(uri)
        }

        fun isMacroSignature(symbol: MCFPPSymbol): Boolean = macroSignatures().contains(macroSignatureKey(symbol))

        fun macro(symbol: MCFPPSymbol): MCFPPSymbol? = macroSignatures()[macroSignatureKey(symbol)]

        fun hasEnumMember(name: String): Boolean = name in enumMembersByName

        fun enumDeclarations(name: String): List<MCFPPSymbol> = enumOwners[name].orEmpty()

        fun enumMembers(owner: MCFPPSymbol): List<MCFPPSymbol> =
            enumMembersByOwner[Triple(owner.uri, owner.namespaceName, owner.name)].orEmpty()

        private fun macroSignatures(): Map<MacroSignatureKey, MCFPPSymbol> {
            macroSignatures?.let { return it }
            return synchronized(this) {
                macroSignatures ?: workspace.orEmpty().asSequence().filter { it.isMacro }
                    .associateBy(::macroSignatureKey).also { macroSignatures = it }
            }
        }

    }

    class DocumentCaches(val analysis: MCFPPDocumentAnalysis) {
        val annotations by lazy { top.mcfpp.language.AnnotationSyntax.fromTree(analysis.analysisText, analysis.compilationUnit) }
        @Volatile var visible: List<MCFPPSymbol>? = null
        @Volatile var implicitNamespaces: Set<String>? = null
        @Volatile var semanticTokens: List<SemanticTokenEntry>? = null
        @Volatile internal var narrowing: MCFPPNarrowing? = null
        val members = ConcurrentHashMap<String, List<MCFPPSymbol>>()
        val references = ConcurrentHashMap<MCFPPReferenceOccurrence, ReferenceResolution>()
    }

    data class ReferenceResolution(val target: MCFPPSymbol?)

    @Volatile var symbolCaches = SymbolCaches()
        private set

    fun workspaceSymbols(query: String = ""): List<MCFPPSymbol> {
        val lowered = query.trim().lowercase()
        val symbols = cachedWorkspaceSymbols()
        if (lowered.isBlank()) {
            return symbols
        }
        return symbols
            .filter {
                it.name.lowercase().contains(lowered) ||
                    (it.containerName?.lowercase()?.contains(lowered) == true) ||
                    (it.namespaceName?.lowercase()?.contains(lowered) == true)
            }
            .sortedBy { it.name }
    }

    fun allAnalyses(): Map<String, MCFPPDocumentAnalysis> {
        val byFile = linkedMapOf<Any, MCFPPDocumentAnalysis>()
        projectIndex.snapshot().fileAnalyses.values.forEach { byFile[it.physicalFile ?: it.uri] = it }
        openAnalyses().values.forEach { byFile[it.physicalFile ?: it.uri] = it }
        // Run previews can open copies of project files in the configured build directory.
        return byFile.values.filterNot { projectIndex.isBuildOutput(it.physicalFile) }.associateBy { it.uri }
    }

    private fun cachedWorkspaceSymbols(): List<MCFPPSymbol> {
        val caches = symbolCaches
        caches.workspace?.let { return it }
        return synchronized(caches) {
            caches.workspace ?: run {
                val librarySymbols = projectIndex.snapshot().librarySymbols
                val macros = librarySymbols.filter { it.isMacro }.associateBy(::macroSignatureKey)
                allAnalyses().values
                    .flatMap { analysis -> analysis.topLevelSymbols + analysis.typeMembers.values.flatten() }
                    .map { symbol ->
                        if (symbol.isNative && !symbol.isMacro)
                            macros[macroSignatureKey(symbol)]?.let(symbol::withMacroMetadata) ?: symbol
                        else symbol
                    }.plus(librarySymbols).distinctBy(::symbolIdentityKey).sortedBy { it.name }
                    .also { caches.workspace = it }
            }
        }
    }

    fun invalidateWorkspaceSymbolCache() {
        symbolCaches = SymbolCaches()
    }

    fun evictDocumentSymbolCache(uri: String) {
        symbolCaches.evictDocument(uri)
    }

    fun isMacroSignature(symbol: MCFPPSymbol): Boolean {
        while (true) {
            val caches = symbolCaches
            cachedWorkspaceSymbols()
            if (caches === symbolCaches) return caches.isMacroSignature(symbol)
        }
    }

    fun withNativeMetadata(symbol: MCFPPSymbol): MCFPPSymbol {
        if (!symbol.isNative || symbol.isMacro) return symbol
        while (true) {
            val caches = symbolCaches
            cachedWorkspaceSymbols()
            if (caches !== symbolCaches) continue
            val macro = caches.macro(symbol) ?: return symbol
            return symbol.withMacroMetadata(macro)
        }
    }

    fun hasEnumMember(name: String): Boolean {
        while (true) {
            val caches = symbolCaches
            cachedWorkspaceSymbols()
            if (caches === symbolCaches) return caches.hasEnumMember(name)
        }
    }

    fun enumDeclarations(name: String): List<MCFPPSymbol> = enumSymbols { it.enumDeclarations(name) }

    fun enumMembers(owner: MCFPPSymbol): List<MCFPPSymbol> = enumSymbols { it.enumMembers(owner) }

    private fun enumSymbols(select: (SymbolCaches) -> List<MCFPPSymbol>): List<MCFPPSymbol> {
        while (true) {
            val caches = symbolCaches
            cachedWorkspaceSymbols()
            if (caches === symbolCaches) return select(caches)
        }
    }

    fun declarationsForDocument(analysis: MCFPPDocumentAnalysis): List<MCFPPSymbol> {
        if (projectIndex.isBuildOutput(analysis.physicalFile)) {
            return analysis.topLevelSymbols + analysis.typeMembers.values.flatten() +
                workspaceSymbols().filter { it.isExternal }
        }
        val project = projectIndex.sourceProject(analysis.uri) ?: return workspaceSymbols()
        return symbolCaches.projectDeclarations.computeIfAbsent(project) {
            val declarations = workspaceSymbols()
            val schemas = projectIndex.entitySchemasForUri(analysis.uri) ?: return@computeIfAbsent declarations
            declarations.filterNot(MCFPPSymbol::isEntitySchemaSymbol) + schemas
        }
    }

    fun visibleGlobalSymbolsForDocument(analysis: MCFPPDocumentAnalysis): List<MCFPPSymbol> {
        val cache = symbolCaches.forDocument(analysis)
        cache.visible?.let { return it }
        val exactImports = analysis.imports.filter { it.importedName != "*" }
        val wildcardNamespaces = analysis.imports.filter { it.importedName == "*" }.map { it.namespace }.toSet()
        val currentNamespace = analysis.namespaceName ?: projectIndex.namespaceForUri(analysis.uri)
        return declarationsForDocument(analysis).filter { symbol ->
            if (symbol.isStdlib || symbol.uri == analysis.uri) {
                return@filter true
            }
            val namespace = symbol.namespaceName ?: projectIndex.namespaceForUri(symbol.uri) ?: return@filter false
            if (namespace == currentNamespace) {
                return@filter true
            }
            if (namespace in wildcardNamespaces) {
                return@filter true
            }
            exactImports.any { imported ->
                if (imported.namespace != namespace) {
                    false
                } else {
                    val owner = normalizeTypeName(symbol.containerName ?: symbol.receiverType)
                    (symbol.topLevel && imported.importedName == symbol.name) ||
                        (symbol.isMacro && imported.importedName == symbol.name) || owner == imported.importedName
                }
            }
        }.also { cache.visible = it }
    }

    fun resolveLocalSymbol(analysis: MCFPPDocumentAnalysis, word: String, position: Position): MCFPPSymbol? {
        val declarations = analysis.declarationsByName[word].orEmpty().filter { it.uri == analysis.uri }
        declarations.firstOrNull { containsPosition(it.range, position) }?.let {
            return it
        }
        val currentTypeScopeId = analysis.innermostTypeScope(position)?.id
        return declarations
            .filter {
                it.kind in setOf(
                    SymbolKind.Variable,
                    SymbolKind.Field,
                    SymbolKind.Function,
                    SymbolKind.Method,
                    SymbolKind.Constructor,
                    SymbolKind.EnumMember,
                    SymbolKind.Class,
                    SymbolKind.Enum,
                    SymbolKind.TypeParameter,
                    SymbolKind.Namespace
                )
            }
            .filter { isBeforeOrEqual(it.range.start, position) }
            .filter {
                when {
                    it.enclosingFunctionScopeId != null -> analysis.isScopeVisible(it.enclosingFunctionScopeId, position)
                    it.enclosingTypeScopeId != null -> it.enclosingTypeScopeId == currentTypeScopeId
                    else -> true
                }
            }
            .maxWithOrNull(
                compareBy<MCFPPSymbol>(
                    { scopePriority(it, analysis) },
                    { it.range.start.line },
                    { it.range.start.character }
                )
            ) ?: if (hasEnumMember(word))
                contextualEnumMembers(analysis, position).firstOrNull { it.name == word } else null
    }

    private fun scopePriority(symbol: MCFPPSymbol, analysis: MCFPPDocumentAnalysis): Int {
        val scope = symbol.enclosingFunctionScopeId ?: symbol.enclosingTypeScopeId ?: return 0
        return analysis.scopeDepth(scope)
    }

    fun resolveGlobalSymbol(analysis: MCFPPDocumentAnalysis, name: String, position: Position,
                            namespaceQualifier: String? = null): MCFPPSymbol? {
        if (namespaceQualifier != null) {
            val namespace = resolveNamespaceQualifier(analysis, namespaceQualifier)
            return declarationsForDocument(analysis).firstOrNull {
                it.topLevel && it.namespaceName == namespace && it.name == name
            }
        }
        val currentTypeName = analysis.innermostTypeScope(position)?.name
        val aliasedImport = analysis.imports.firstOrNull { it.alias == name }
        if (aliasedImport != null) {
            return workspaceSymbols()
                .asSequence()
                .filter { it.topLevel }
                .filter { it.name == aliasedImport.importedName && it.namespaceName == aliasedImport.namespace }
                .maxWithOrNull(compareBy<MCFPPSymbol>({ it.range.start.line }, { it.range.start.character }))
        }
        return visibleGlobalSymbolsForDocument(analysis)
            .asSequence()
            .filter { it.name == name }
            .filter { isAccessibleByOriginalName(analysis, it) }
            .filter { isGlobalSymbolVisibleAt(it, currentTypeName) }
            .maxWithOrNull(
                compareBy<MCFPPSymbol>(
                    { globalSymbolPriority(it, currentTypeName) },
                    { it.range.start.line },
                    { it.range.start.character }
                )
            )
    }

    fun isAccessibleByOriginalName(analysis: MCFPPDocumentAnalysis, symbol: MCFPPSymbol): Boolean {
        if (symbol.uri == analysis.uri) {
            return true
        }
        val namespace = symbol.namespaceName ?: projectIndex.namespaceForUri(symbol.uri) ?: return false
        val currentNamespace = analysis.namespaceName ?: projectIndex.namespaceForUri(analysis.uri)
        if (namespace == currentNamespace || symbol.isStdlib && namespace in implicitNamespaces(analysis)) {
            return true
        }
        if (analysis.imports.any { it.namespace == namespace && it.importedName == "*" && it.alias == null }) {
            return true
        }
        return analysis.imports.any {
            it.namespace == namespace && it.importedName == symbol.name && it.alias == null
        }
    }

    private fun implicitNamespaces(analysis: MCFPPDocumentAnalysis): Set<String> {
        val cache = symbolCaches.forDocument(analysis)
        return cache.implicitNamespaces ?: (projectIndex.sourceProject(analysis.uri)?.implicitNamespaces
            ?: ProjectConfiguration.DEFAULT_IMPLICIT_NAMESPACES).toSet().also { cache.implicitNamespaces = it }
    }

    private fun isGlobalSymbolVisibleAt(symbol: MCFPPSymbol, currentTypeName: String?): Boolean {
        if (symbol.topLevel) {
            return true
        }
        if (currentTypeName == null) {
            return false
        }
        return symbol.containerName == currentTypeName || symbol.receiverType == currentTypeName
    }

    private fun globalSymbolPriority(symbol: MCFPPSymbol, currentTypeName: String?): Int {
        return when {
            currentTypeName != null && (symbol.containerName == currentTypeName || symbol.receiverType == currentTypeName) -> 2
            symbol.topLevel -> 1
            else -> 0
        }
    }

    data class NamespacePrefix(val spelling: String, val start: Int)

    fun namespaceQualifierBefore(analysis: MCFPPDocumentAnalysis, position: Position, typeContext: Boolean = false): NamespacePrefix? {
        val line = analysis.line(position.line)
        val prefix = line.substring(0, position.character.coerceIn(0, line.length))
        val match = NAMESPACE_QUALIFIER_AT_CURSOR.find(prefix) ?: return null
        val beforeQualifier = prefix.substring(0, match.range.first)
        if (VARIABLE_PREFIX_AT_CURSOR.containsMatchIn(beforeQualifier) || typeContext &&
            top.mcfpp.language.CompletionScope.isCallableParameterType(
                analysis.text.substring(0, MCFPPTextChanges.positionToOffset(analysis.text,
                    Position(position.line, match.range.first + match.value.indexOf(':') + 1))))) return null
        val qualifier = match.groupValues[1]
        if (beforeQualifier.trimEnd().lastOrNull() in setOf('(', '<', ',')) {
            if (!typeContext) return null
            val namespace = resolveNamespaceQualifier(analysis, qualifier)
            if (!top.mcfpp.language.CompletionScope.isTypeArgumentOrCast(beforeQualifier) &&
                declarationsForDocument(analysis).none { it.topLevel && it.namespaceName == namespace }) return null
        }
        return NamespacePrefix(qualifier, match.range.first)
    }

    fun resolveImportedTypeName(analysis: MCFPPDocumentAnalysis, typeName: String): String? {
        if (typeName.any { it in "({<" } || MCFPPLiteralTypes.enumMember(typeName) != null ||
            MCFPPLiteralTypes.scalar(typeName) != null) return typeName
        val normalized = normalizeTypeName(typeName) ?: return null
        val imported = analysis.imports.firstOrNull { candidate ->
            candidate.importedName != "*" && candidate.alias == normalized
        } ?: return normalized
        val isType = workspaceSymbols().any { symbol ->
            symbol.topLevel && symbol.kind in TYPE_SYMBOL_KINDS &&
                symbol.namespaceName == imported.namespace && symbol.name == imported.importedName
        }
        return if (isType) imported.importedName else normalized
    }

    fun resolveTypeSymbol(typeName: String, owner: MCFPPSymbol): MCFPPSymbol? {
        val simpleName = normalizeTypeName(typeName) ?: return null
        val explicitNamespace = typeName
            .substringBefore('<')
            .substringBefore('?')
            .substringBeforeLast(':', missingDelimiterValue = "")
            .trim()
            .takeIf { it.isNotEmpty() }
        val candidates = workspaceSymbols().filter { candidate ->
            candidate.topLevel && candidate.kind in TYPE_SYMBOL_KINDS && candidate.name == simpleName
        }
        if (explicitNamespace != null) {
            return candidates.firstOrNull { it.namespaceName == explicitNamespace }
        }
        val ownerAnalysis = allAnalyses()[owner.uri]
        if (ownerAnalysis != null) {
            visibleGlobalSymbolsForDocument(ownerAnalysis)
                .firstOrNull { candidate ->
                    candidate.topLevel && candidate.kind in TYPE_SYMBOL_KINDS && candidate.name == simpleName
                }
                ?.let { return it }
        }
        return candidates.firstOrNull { it.namespaceName == owner.namespaceName }
            ?: candidates.singleOrNull()
    }

    private companion object {
        private val NAMESPACE_QUALIFIER_AT_CURSOR = Regex("([A-Za-z_][A-Za-z0-9_.]*)\\s*:\\s*[A-Za-z_0-9]*$")
        private val VARIABLE_PREFIX_AT_CURSOR = Regex("\\b(?:var|const|external)\\s*$")
    }
}
