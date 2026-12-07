package top.mcfpp.lsp

import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import top.mcfpp.antlr.mcfppParser as P
import top.mcfpp.antlr.mcfppParserBaseVisitor
import top.mcfpp.language.StructuralTypes
import top.mcfpp.syntax.IdentifierSyntax

internal class MCFPPTemplateInheritance(
    private val workspace: MCFPPWorkspaceView,
    private val analysis: MCFPPDocumentAnalysis,
) {
    private val analyses by lazy(workspace::allAnalyses)
    private val types by lazy {
        workspace.declarationsForDocument(analysis).filter { it.topLevel && it.kind in TYPE_DEFINITION_SYMBOL_KINDS }
            .groupBy { it.name }
    }
    private val parents = mutableMapOf<MCFPPSymbol, List<MCFPPSymbol>>()

    fun candidate(symbol: MCFPPSymbol, child: String, entity: Boolean): Boolean {
        val target = expand(symbol) ?: return false
        val owner = analysis.topLevelSymbols.firstOrNull { it.name == child && (it.isDataTemplate || it.isEntityTemplate) }
        return accepts(target, entity) && target != owner && (owner == null || !reaches(target, owner))
    }

    fun diagnostics(): List<Diagnostic> {
        val declarations = analysis.topLevelSymbols.filter { it.isDataTemplate || it.isEntityTemplate }
            .associateBy { it.selectionRange.start }
        val result = mutableListOf<Diagnostic>()
        val visitor = object : mcfppParserBaseVisitor<Unit>() {
            override fun visitTemplateDeclaration(ctx: P.TemplateDeclarationContext) {
                val token = ctx.compoundDeclaration()?.declarationName()?.classWithoutNamespace()?.Identifier()?.symbol
                val owner = token?.let { declarations[Position(it.line - 1, it.charPositionInLine)] }
                if (owner != null) checkParents(ctx.compoundDeclaration().extendName(), owner, result)
                super.visitTemplateDeclaration(ctx)
            }
        }
        analysis.compilationUnit?.let(visitor::visit)
        return result
    }

    private fun checkParents(syntax: List<P.ExtendNameContext>, owner: MCFPPSymbol, diagnostics: MutableList<Diagnostic>) {
        val seen = hashSetOf<Pair<String, String>>()
        for (parent in syntax) {
            if (parent.className()?.classWithoutNamespace()?.Identifier() == null || parent.start.startIndex < 0) continue
            val spelling = parent.className().text
            val resolved = resolve(spelling, owner)?.let(::expand)
            val arguments = StructuralTypes.compact(parent.readOnlyArgs()?.text.orEmpty())
            val problem = when {
                resolved == null -> "Parent '$spelling' does not name a visible template"
                !resolved.isDataTemplate && !resolved.isEntityTemplate -> "Parent '$spelling' is not a template"
                resolved.isFinal -> "Cannot extend final template '$spelling'"
                owner.isEntityTemplate && !resolved.isEntityTemplate -> "An entity template must inherit an entity template"
                !owner.isEntityTemplate && resolved.isEntityTemplate -> "A data template cannot inherit an entity template"
                !seen.add(symbolIdentityKey(resolved) to arguments) -> "Template '$spelling' is listed more than once"
                reaches(resolved, owner) -> "Cyclic inheritance through '$spelling'"
                else -> null
            }
            problem?.let {
                val range = Range(offsetToPosition(analysis.analysisText, parent.start.startIndex),
                    offsetToPosition(analysis.analysisText, parent.stop.stopIndex + 1))
                diagnostics += Diagnostic(range, it, DiagnosticSeverity.Error, "mcfpp")
            }
        }
        if (owner.isEntityTemplate && syntax.size != 1 &&
            !(owner.namespaceName == "mcfpp.minecraft.entity" && owner.name == "Entity")) {
            diagnostics += Diagnostic(owner.selectionRange, "An entity template must declare exactly one parent",
                DiagnosticSeverity.Error, "mcfpp")
        }
    }

    private fun reaches(from: MCFPPSymbol, target: MCFPPSymbol): Boolean {
        val pending = ArrayDeque(listOf(from))
        val seen = hashSetOf<MCFPPSymbol>()
        while (pending.isNotEmpty()) {
            val next = pending.removeLast()
            if (next == target) return true
            if (!seen.add(next)) continue
            pending.addAll(parents.getOrPut(next) { next.superTypes.mapNotNull { resolve(it, next)?.let(::expand) } })
        }
        return false
    }

    private fun expand(symbol: MCFPPSymbol): MCFPPSymbol? {
        var target = symbol
        val visited = hashSetOf<MCFPPSymbol>()
        while (target.kind == org.eclipse.lsp4j.SymbolKind.TypeParameter) {
            if (!visited.add(target)) return null
            target = target.typeName?.let { resolve(it, target) } ?: return null
        }
        return target
    }

    private fun resolve(text: String, owner: MCFPPSymbol): MCFPPSymbol? {
        val simple = sourceIdentifier(text.substringBefore('<').substringAfterLast(':').trim()) ?: return null
        val source = if (owner.uri == analysis.uri) analysis else analyses[owner.uri]
        val qualifier = text.substringBefore('<').substringBeforeLast(':', "").trim().takeIf(String::isNotEmpty)
        if (qualifier != null) {
            val namespace = source?.let { resolveNamespaceQualifier(it, qualifier) } ?: qualifier
            return types[simple]?.firstOrNull { it.namespaceName == namespace }
        }
        val imported = source?.imports?.firstOrNull { it.importedName != "*" && it.alias == simple }
        if (imported != null)
            return types[imported.importedName]?.firstOrNull { it.namespaceName == imported.namespace }
        val candidates = types[simple].orEmpty()
        return candidates.firstOrNull { it.uri == owner.uri }
            ?: candidates.firstOrNull { it.namespaceName == owner.namespaceName }
            ?: source?.imports?.firstNotNullOfOrNull { imported ->
                candidates.firstOrNull {
                    it.namespaceName == imported.namespace && imported.alias == null &&
                        (imported.importedName == "*" || imported.importedName == simple)
                }
            }
            ?: candidates.firstOrNull { it.isStdlib && it.isEntityTemplate && it.namespaceName == "mcfpp.minecraft.entity" }
            ?: candidates.firstOrNull { it.isStdlib && it.namespaceName in implicitNamespaces }
    }

    private fun accepts(symbol: MCFPPSymbol, entity: Boolean): Boolean =
        !symbol.isFinal && if (entity) symbol.isEntityTemplate else symbol.isDataTemplate

    private companion object {
        val implicitNamespaces = setOf("mcfpp.lang", "mcfpp.sys", "mcfpp")
    }
}
