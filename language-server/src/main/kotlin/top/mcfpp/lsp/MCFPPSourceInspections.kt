package top.mcfpp.lsp

import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.DiagnosticTag
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.SymbolKind
import top.mcfpp.language.AnnotationCatalog

internal const val UNUSED_IMPORT = "mcfpp.unused-import"
internal const val UNUSED_DECLARATION = "mcfpp.unused-declaration"

internal class MCFPPSourceInspections(
    private val workspace: MCFPPWorkspaceView,
    private val document: MCFPPDocumentAnalysis,
) {
    fun diagnostics(checkCurrent: () -> Unit): List<Diagnostic> = buildList {
        val syntax = workspace.symbolCaches.forDocument(document).annotations
        val locals = document.symbols.filter {
            it.kind in setOf(SymbolKind.Variable, SymbolKind.Constant) && it.enclosingFunctionScopeId != null &&
                !it.isParameter && !it.isSynthetic && it.name != "_"
        }
        for (local in locals) {
            checkCurrent()
            val used = document.referenceOccurrencesByName[local.name].orEmpty().any {
                // An ordinary assignment only writes the local. Compound assignments also read it.
                val read = !it.isAssignmentTarget ||
                    !document.line(it.range.end.line).substring(it.range.end.character).trimStart().startsWith("=")
                read && !it.isNamedArgument && workspace.resolveReferenceOccurrence(document, it)?.let { target ->
                    sameSymbol(target, local)
                } == true
            }
            if (!used) add(unused(local.range, "Unused variable", UNUSED_DECLARATION))
        }

        val project = workspace.projectForUri(document.uri)
        val namespace = document.namespaceName ?: project?.rootNamespace
        val exported = project?.entrypoints?.values.orEmpty().toSet()
        val annotated = syntax.uses().map { it.manualFunctionOffset() }.toSet()
        val functions = document.topLevelSymbols.filter {
            it.kind == SymbolKind.Function && it.receiverType == null && !it.isAbstract && !it.isNative &&
                it.name != "_" && it.range != it.fullRange &&
                MCFPPTextChanges.positionToOffset(document.text, it.range.start) !in annotated &&
                "$namespace:${it.name}" !in exported
        }
        for (function in unusedFunctions(functions, namespace, checkCurrent)) {
            add(unused(function.range, "Unused function", UNUSED_DECLARATION))
        }
        for (imported in unusedImports(checkCurrent)) {
            imported.range?.let { add(unused(it, "Unused import", UNUSED_IMPORT)) }
        }
    }

    private fun unusedFunctions(
        functions: List<MCFPPSymbol>, namespace: String?, checkCurrent: () -> Unit,
    ): List<MCFPPSymbol> {
        val remaining = functions.groupBy { it.name }.mapValues { (_, symbols) -> symbols.toMutableList() }.toMutableMap()
        if (remaining.isEmpty()) return emptyList()
        // Visit the indexed files once for all declarations in the document. Closed files retain their reference index.
        for (other in workspace.allAnalyses().values) {
            checkCurrent()
            for (imported in other.imports) {
                if (other.uri != document.uri && imported.namespace == namespace) remaining.remove(imported.importedName)
            }
            val names = if (remaining.size < other.referenceOccurrencesByName.size) remaining.keys.toList()
                else other.referenceOccurrencesByName.keys.filter { it in remaining }
            val endOfImports = other.imports.lastOrNull()?.range?.end
            for (name in names) {
                val candidates = remaining[name] ?: continue
                for (reference in other.referenceOccurrencesByName[name].orEmpty()) {
                    if (reference.isNamedArgument || endOfImports != null && isBeforeOrEqual(reference.range.end, endOfImports)) continue
                    val target = workspace.resolveReferenceOccurrence(other, reference) ?: continue
                    candidates.removeAll { sameSymbol(target, it) &&
                        (other.uri != document.uri || !containsPosition(it.fullRange, reference.range.start)) }
                }
                if (candidates.isEmpty()) remaining.remove(name)
            }
            if (remaining.isEmpty()) break
        }
        return remaining.values.flatten()
    }

    fun unusedImports(checkCurrent: () -> Unit = {}): List<MCFPPImport> {
        if (document.imports.isEmpty() || document.parserDiagnostics.any { it.severity == DiagnosticSeverity.Error }) return emptyList()
        val endOfImports = document.imports.last().range?.end ?: return emptyList()
        val usedNames = mutableMapOf<String, MutableSet<String?>>()
        val qualifiers = mutableSetOf<String>()
        val namespace = document.namespaceName ?: workspace.namespaceForUri(document.uri)
        for ((name, occurrences) in document.referenceOccurrencesByName) {
            checkCurrent()
            for (reference in occurrences) {
                if (isBeforeOrEqual(reference.range.end, endOfImports) || reference.isNamedArgument) continue
                val qualifier = reference.namespaceQualifier
                if (qualifier != null) {
                    qualifiers.add(qualifier)
                    continue
                }
                if (document.receiverBefore(reference.range.end) != null) continue
                val target = workspace.resolveReferenceOccurrence(document, reference)
                if (target?.uri == document.uri) continue
                val owner = target?.let { it.namespaceName ?: workspace.namespaceForUri(it.uri) }
                usedNames.getOrPut(name, ::mutableSetOf).add(owner)
            }
        }

        val annotations = workspace.symbolCaches.forDocument(document).annotations.uses()
        val visibleAnnotations = if (annotations.isEmpty()) emptyMap() else workspace.annotations.visibleAnnotations(document)
        for (annotation in annotations) {
            val owner = AnnotationCatalog.resolve(visibleAnnotations, annotation.name(), annotation.target())?.namespace()
            usedNames.getOrPut(annotation.name(), ::mutableSetOf).add(owner)
        }
        val usedNamespaces = usedNames.values.flatten().toSet()
        return document.imports.filterNot { imported ->
            when {
                // Imported JVM/native types and nested classes may be consumed indirectly.
                imported.source != null || '.' in imported.importedName -> true
                imported.importedName == "*" && imported.alias != null -> imported.alias in qualifiers
                imported.importedName == "*" -> imported.namespace != namespace && imported.namespace in usedNamespaces
                else -> usedNames[imported.alias ?: imported.importedName]?.any { it == null || it == imported.namespace } == true
            }
        }
    }

    private fun unused(range: Range, message: String, code: String) =
        Diagnostic(range, message, DiagnosticSeverity.Warning, "mcfpp").apply {
            setCode(code)
            tags = listOf(DiagnosticTag.Unnecessary)
        }
}
