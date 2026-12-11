package top.mcfpp.lsp

import org.eclipse.lsp4j.*
import org.eclipse.lsp4j.jsonrpc.messages.Either
import top.mcfpp.language.AnnotationCatalog
import top.mcfpp.language.AnnotationCatalog.Target
import top.mcfpp.language.AnnotationEditorSites
import top.mcfpp.language.AnnotationSyntax
import top.mcfpp.language.McfppDocumentationData
import java.nio.file.Files

data class MCFPPRunnable(val id: String, val range: Range, val test: Boolean)

internal class MCFPPAnnotationQueries(private val workspace: MCFPPWorkspaceView, private val projects: MCFPPProjectIndex) {
    private fun syntax(analysis: MCFPPDocumentAnalysis) = workspace.symbolCaches.forDocument(analysis).annotations

    private fun visibleAnnotations(analysis: MCFPPDocumentAnalysis): Map<String, AnnotationCatalog.Entry> {
        val syntax = syntax(analysis)
        return AnnotationCatalog.visible(syntax.namespace() ?: projects.namespaceForUri(analysis.uri).orEmpty(),
            syntax.imports(), projects.sourceProject(analysis.uri)?.annotations.orEmpty(), "/src/test/mcfpp/" in analysis.uri)
    }

    fun completion(analysis: MCFPPDocumentAnalysis, position: Position): List<CompletionItem>? {
        val source = analysis.analysisText
        val caret = MCFPPTextChanges.positionToOffset(source, position)
        AnnotationEditorSites.nameAt(source, caret)?.let { site ->
            val targets = syntax(analysis).nameAt(site.start())?.target()?.let(::setOf) ?: site.targets()
            val prefix = source.substring(site.start() + 1, caret)
            return AnnotationCatalog.forTarget(visibleAnnotations(analysis), targets).filterKeys { it.startsWith(prefix) }.map { (name, entry) ->
                val required = entry.signatures()?.firstOrNull().orEmpty()
                val insertArguments = !site.hasArguments() && required.isNotEmpty()
                CompletionItem("@$name").apply {
                    kind = CompletionItemKind.Keyword
                    detail = entry.signatures()?.joinToString("  ") { entry.signature(name, it) } ?: "@$name(…)"
                    val edit = if (!insertArguments) "@$name" else {
                        val parameters = required.mapIndexed { index, parameter ->
                            val placeholder = "\${${index + 1}}"
                            if (parameter.type() == "string") "\"$placeholder\"" else placeholder
                        }
                        val space = if (Target.PARAMETER in targets && source.getOrNull(site.end())?.isWhitespace() != true) " " else ""
                        insertTextFormat = InsertTextFormat.Snippet
                        "@$name(${parameters.joinToString(", ")})$space\$0"
                    }
                    textEdit = Either.forLeft(TextEdit(analysis.annotationRange(site.start(), site.end()), edit))
                }
            }
        }
        val site = AnnotationEditorSites.argumentsAt(source, caret) ?: return null
        val entry = AnnotationCatalog.forTarget(visibleAnnotations(analysis), site.targets())[site.name()] ?: return null
        if (entry.signatures().orEmpty().none { it.getOrNull(site.index())?.values() == "resourceKind" }) return null
        val kindSite = AnnotationEditorSites.kindAt(source, caret, site) ?: return null
        val prefix = source.substring(kindSite.start(), caret)
        return workspace.resources.annotationKinds(analysis).filter { it.startsWith(prefix) }.map { kind ->
            CompletionItem(kind).apply {
                this.kind = CompletionItemKind.Value
                detail = "Resource kind"
                val replacement = if (kindSite.quoted()) kind else "\"$kind\""
                textEdit = Either.forLeft(TextEdit(analysis.annotationRange(kindSite.start(), kindSite.end()), replacement))
            }
        }
    }

    fun signatureHelp(analysis: MCFPPDocumentAnalysis, position: Position): SignatureHelp? {
        val source = analysis.analysisText
        val site = AnnotationEditorSites.argumentsAt(source, MCFPPTextChanges.positionToOffset(source, position)) ?: return null
        val entry = AnnotationCatalog.forTarget(visibleAnnotations(analysis), site.targets())[site.name()] ?: return null
        val signatures = entry.signatures() ?: return null
        if (signatures.isEmpty()) return null
        val items = signatures.map { parameters ->
            SignatureInformation(entry.signature(site.name(), parameters)).apply {
                this.parameters = parameters.map { ParameterInformation(it.label()) }
                activeParameter = site.index().takeIf { it < parameters.size }
            }
        }
        val active = signatures.indexOfFirst { site.index() < it.size }.coerceAtLeast(0)
        return SignatureHelp(items, active, items[active].activeParameter)
    }

    private fun reference(analysis: MCFPPDocumentAnalysis, position: Position): Pair<AnnotationSyntax.Use, AnnotationCatalog.Entry>? {
        val offset = MCFPPTextChanges.positionToOffset(analysis.analysisText, position)
        val use = syntax(analysis).nameAt(offset) ?: return null
        val entry = AnnotationCatalog.resolve(visibleAnnotations(analysis), use.name(), use.target()) ?: return null
        return use to entry
    }

    fun documentation(analysis: MCFPPDocumentAnalysis, position: Position): McfppDocumentationData? {
        val (use, entry) = reference(analysis, position) ?: return null
        val signatures = entry.signatures()?.joinToString("\n") { entry.signature(use.name(), it) } ?: "@${use.name()}(…)"
        return McfppDocumentationData(signatures, null, entry.namespace(), null, null, null)
    }

    fun definition(analysis: MCFPPDocumentAnalysis, position: Position): Pair<Range, Location>? {
        val (use, entry) = reference(analysis, position) ?: return null
        val member = entry.sourceMember() ?: return null
        val source = entry.sourceFile() ?: return null
        val line = entry.sourceLine()
        val column = entry.sourceColumn()
        val location = if (line != null && column != null) {
            MCFPPValueMembers.annotationSource(source, Range(Position(line, column), Position(line, column + member.length)))
        } else {
            val root = projects.sourceProject(analysis.uri)?.root ?: return null
            val pattern = Regex("\\b(?:class|interface|object)\\s+(${Regex.escape(member)})\\b")
            listOf("src/main/kotlin", "src/main/java", "src/test/kotlin", "src/test/java")
                .map { root.resolve(it).resolve(source).normalize() }
                .filter { it.startsWith(root) && Files.isRegularFile(it) }.firstNotNullOfOrNull { file ->
                runCatching { Files.readAllLines(file) }.getOrNull()?.withIndex()?.firstNotNullOfOrNull { (row, text) ->
                    pattern.find(text)?.groups?.get(1)?.range?.let { range ->
                        Location(file.toUri().toString(), Range(Position(row, range.first), Position(row, range.last + 1)))
                    }
                }
            }
        } ?: return null
        return analysis.annotationRange(use.start(), use.nameEnd()) to location
    }

    fun diagnostics(analysis: MCFPPDocumentAnalysis): List<Diagnostic> = AnnotationSyntax.issues(syntax(analysis), visibleAnnotations(analysis), true)
        .map { issue ->
            Diagnostic(analysis.annotationRange(issue.start(), issue.end()), issue.message(), DiagnosticSeverity.Error, "mcfpp")
                .apply { setCode(if (issue.unresolvedName()) top.mcfpp.language.ReferenceDiagnostics.UNKNOWN_ANNOTATION else "mcfpp.annotation") }
        }

    fun runnables(analysis: MCFPPDocumentAnalysis): List<MCFPPRunnable> {
        if (projects.sourceProject(analysis.uri) == null) return emptyList()
        val namespace = analysis.namespaceName ?: projects.namespaceForUri(analysis.uri) ?: return emptyList()
        val test = "/src/test/mcfpp/" in analysis.uri
        val visible = visibleAnnotations(analysis)
        val annotated = syntax(analysis).uses().filter { use ->
            if (use.manualFunctionOffset() < 0 || use.arguments().isNotEmpty()) return@filter false
            val provider = AnnotationCatalog.resolve(visible, use.name(), use.target())
            if (test) provider?.namespace() == "mcfpp.test" && provider.name() == "Test"
            else AnnotationSyntax.isManualRun(provider)
        }.groupingBy { it.manualFunctionOffset() }.eachCount()
        return analysis.topLevelSymbols.mapNotNull { symbol ->
            if (symbol.kind != SymbolKind.Function) return@mapNotNull null
            val offset = MCFPPTextChanges.positionToOffset(analysis.analysisText, symbol.selectionRange.start)
            if (annotated[offset] == 1) MCFPPRunnable("$namespace:${symbol.name}", symbol.selectionRange, test) else null
        }
    }

    private fun MCFPPDocumentAnalysis.annotationRange(start: Int, end: Int) =
        Range(offsetToPosition(analysisText, start), offsetToPosition(analysisText, end))
}
