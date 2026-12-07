package top.mcfpp.lsp

import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.SymbolKind

internal class MCFPPCompletionRanking(
    private val workspace: MCFPPWorkspaceView,
    private val analysis: MCFPPDocumentAnalysis,
    private val position: Position,
    expectedTypes: () -> List<String> = { emptyList() },
) {
    private val checker by lazy { workspace.typeChecker(analysis) }
    private val expected by lazy { expectedTypes().filterNot { it in setOf("any", "object", "Type", "type", "?") } }
    private val relevanceByType = mutableMapOf<String, Int>()
    private val namespace by lazy { analysis.namespaceName ?: workspace.namespaceForUri(analysis.uri) }

    fun symbol(item: CompletionItem, symbol: MCFPPSymbol, autoImport: Boolean = false): CompletionItem {
        val scope = when {
            autoImport -> Scope.UNIMPORTED
            symbol.uri == analysis.uri && symbol.enclosingFunctionScopeId != null -> Scope.LOCAL
            symbol.uri == analysis.uri -> Scope.FILE
            !symbol.isStdlib && namespace != null && symbol.namespaceName == namespace -> Scope.NAMESPACE
            else -> Scope.IMPORTED
        }
        val type = if (expected.isEmpty()) null else when {
            symbol.kind == SymbolKind.Class -> symbol.name
            symbol.uri == analysis.uri && symbol.kind in setOf(SymbolKind.Variable, SymbolKind.Field) ->
                workspace.narrowedReadType(analysis, symbol, position) ?: symbol.typeName ?: checker.declarationType(symbol)
            else -> symbol.typeName
        }
        return apply(item, scope, relevance(type))
    }

    fun contextual(item: CompletionItem) = apply(item, Scope.LOCAL, 0)
    fun builtin(item: CompletionItem) = apply(item, Scope.IMPORTED, 2)

    private fun relevance(type: String?): Int {
        if (type == null || type in setOf("any", "object", "?", "void")) return 2
        return relevanceByType.getOrPut(type) {
            when {
                expected.any { MCFPPTypePredicates.sameType(it, type) } -> 0
                expected.any { checker.isAssignable(it, type) } -> 1
                else -> 3
            }
        }
    }

    private fun apply(item: CompletionItem, scope: Scope, relevance: Int): CompletionItem = item.apply {
        sortText = "${scope.ordinal}$relevance:$label:${detail.orEmpty()}"
    }

    private enum class Scope { LOCAL, FILE, NAMESPACE, IMPORTED, UNIMPORTED }
}
