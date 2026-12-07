package top.mcfpp.lsp

import org.eclipse.lsp4j.InlayHint
import org.eclipse.lsp4j.InlayHintKind
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.SymbolKind
import org.eclipse.lsp4j.jsonrpc.messages.Either
import top.mcfpp.language.EntityBuiltins
import top.mcfpp.language.McfppCodeMask
import top.mcfpp.syntax.IdentifierSyntax

internal class MCFPPInferredTypeHints(
    private val workspace: MCFPPWorkspaceView,
    private val document: MCFPPDocumentAnalysis,
) {
    private val typesByName by lazy {
        workspace.declarationsForDocument(document).filter { it.topLevel && it.kind in TYPE_SYMBOL_KINDS }.groupBy { it.name }
    }
    private val visibleTypesByName = mutableMapOf<String, List<MCFPPSymbol>>()

    fun at(position: Position, type: String): InlayHint =
        InlayHint(position, Either.forLeft(": ${displayType(type, position)}")).apply {
            kind = InlayHintKind.Type
            paddingLeft = false
            paddingRight = true
            setTooltip(type)
        }

    private fun displayType(type: String, position: Position): String {
        if (':' !in type) return type
        val mask = McfppCodeMask.scan(type, type.length)
        return qualifiedType.replace(type) { match ->
            if (!mask.includes(match.range.first)) return@replace match.value
            val (qualifier, spelling) = match.destructured
            val namespace = resolveNamespaceQualifier(document, qualifier)
            val name = IdentifierSyntax.canonicalName(spelling)
            shortName(namespace, name, position) ?: match.value
        }
    }

    private fun shortName(namespace: String, name: String, position: Position): String? {
        val declared = typesByName[name].orEmpty()
        if (declared.none { represents(it, namespace) }) return null
        val alias = document.imports.firstOrNull { it.namespace == namespace && it.importedName == name }?.alias
        if (alias != null && !hasLocalTypeParameter(alias, position) && visibleTypes(alias).isEmpty() &&
            document.imports.count { it.alias == alias } == 1) return IdentifierSyntax.sourceSpelling(alias)

        if (hasLocalTypeParameter(name, position) ||
            document.imports.any { it.alias == name && it.importedName != "*" && (it.namespace != namespace || it.importedName != name) })
            return null
        val candidates = visibleTypes(name).ifEmpty { declared }
        return IdentifierSyntax.sourceSpelling(name).takeIf { candidates.all { represents(it, namespace) } }
    }

    private fun represents(symbol: MCFPPSymbol, namespace: String): Boolean {
        val owner = symbol.namespaceName ?: workspace.namespaceForUri(symbol.uri)
        return owner == namespace || namespace == "mcfpp.minecraft.entity" && owner == "mcfpp.lang" &&
            symbol.isSynthetic && symbol.isStdlib && symbol.name in EntityBuiltins.TYPES
    }

    private fun visibleTypes(name: String): List<MCFPPSymbol> = visibleTypesByName.getOrPut(name) {
        typesByName[name].orEmpty().filter { workspace.isAccessibleByOriginalName(document, it) }
    }

    private fun hasLocalTypeParameter(name: String, position: Position): Boolean =
        document.declarationsByName[name].orEmpty().any {
            it.kind == SymbolKind.TypeParameter && document.isScopeVisible(it.enclosingFunctionScopeId ?: it.enclosingTypeScopeId, position)
        }

    private companion object {
        const val identifier = "[\\p{L}_][\\p{L}\\p{Nd}_]*"
        val qualifiedType = Regex("(?<![\\p{L}\\p{Nd}_.])($identifier(?:\\.$identifier)*):($identifier|`[^`\\r\\n]+`)(?![\\p{L}\\p{Nd}_:])")
    }
}
