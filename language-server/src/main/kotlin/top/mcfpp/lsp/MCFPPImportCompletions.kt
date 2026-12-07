package top.mcfpp.lsp

import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionItemKind
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.SymbolKind
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.jsonrpc.messages.Either
import top.mcfpp.language.ImportCompletionSite
import top.mcfpp.syntax.IdentifierSyntax

internal class MCFPPImportCompletions(private val workspace: MCFPPWorkspaceView) {
    fun at(analysis: MCFPPDocumentAnalysis, position: Position, offset: Int): List<CompletionItem>? {
        val site = ImportCompletionSite.at(analysis.text, offset) ?: return null
        val start = offsetToPosition(analysis.text, site.start())
        val files = workspace.declarationsForDocument(analysis).asSequence()
        fun item(label: String, spelling: String, kind: CompletionItemKind, detail: String? = null) =
            CompletionItem(label).apply {
                this.kind = kind
                this.detail = detail
                textEdit = Either.forLeft(TextEdit(Range(start, position), spelling))
            }
        if (site.namespace() == null) {
            val hasColon = analysis.line(position.line).drop(position.character).trimStart().startsWith(':')
            return files.mapNotNull(::namespace).filter(String::isNotEmpty).distinct().sorted()
                .map { ImportCompletionSite.sourcePath(it) }.filter(site::matches)
                .map { item(it, if (hasColon) it else "$it:", CompletionItemKind.Module) }.toList()
        }
        return buildList {
            if (site.matches("*")) add(item("*", "*", CompletionItemKind.Keyword, "All symbols"))
            files.filter(::importable).filter { namespace(it) == site.namespace() }.distinctBy { it.name }
                .forEach { symbol ->
                    val spelling = IdentifierSyntax.sourceSpelling(symbol.name)
                    if (site.matches(spelling)) add(item(symbol.name, spelling, symbol.toCompletionKind(), site.namespace()))
                }
        }
    }

    fun symbols(analysis: MCFPPDocumentAnalysis, position: Position, visible: List<CompletionItem>,
                ranking: MCFPPCompletionRanking,
              include: (MCFPPSymbol) -> Boolean = { true }): List<CompletionItem> {
        val line = analysis.line(position.line)
        val escaped = escapedIdentifierRange(line, position.character)
        val end = position.character.coerceIn(0, line.length)
        val start = escaped?.first ?: line.sourceIdentifierStart(end) ?: end
        val prefix = line.substring(start, end).removePrefix("`")
        if (prefix.isEmpty()) return emptyList()
        val current = analysis.namespaceName ?: workspace.namespaceForUri(analysis.uri)
        val visibleNames = visible.mapTo(hashSetOf()) { it.label }
        val imports = analysis.imports
        return workspace.declarationsForDocument(analysis).asSequence()
            .filter { importable(it) && it.name.startsWith(prefix, ignoreCase = true) && include(it) }
            .mapNotNull { symbol ->
                val namespace = namespace(symbol)?.takeIf { it.isNotEmpty() && it != current } ?: return@mapNotNull null
                if (workspace.isAccessibleByOriginalName(analysis, symbol) ||
                    imports.any { it.namespace == namespace && it.importedName == symbol.name }) return@mapNotNull null
                Triple(symbol, namespace, IdentifierSyntax.sourceSpelling(symbol.name))
            }
            .distinctBy { (symbol, namespace) -> symbol.name to namespace }
            .take(128)
            .map { (symbol, namespace, spelling) ->
                val label = "${ImportCompletionSite.sourcePath(namespace)}:$spelling"
                val header = importHeader(analysis, label)
                val replacementStart = Position(position.line, start)
                val replacementEnd = escaped?.let { Position(position.line, it.last + 1) } ?: position
                val existingAlias = imports.firstOrNull { it.namespace == namespace && it.importedName == "*" }?.alias
                val needsQualifier = symbol.name in visibleNames || header.position == replacementStart
                val reference = when {
                    !needsQualifier -> spelling
                    existingAlias != null && existingAlias !in visibleNames -> "${IdentifierSyntax.sourceSpelling(existingAlias)}:$spelling"
                    else -> label
                }
                val item = CompletionItem(symbol.name).apply {
                    kind = symbol.toCompletionKind()
                    detail = label
                    textEdit = Either.forLeft(TextEdit(Range(replacementStart, replacementEnd), reference))
                    if (!needsQualifier) additionalTextEdits = listOf(header.insert(label))
                }
                ranking.symbol(item, symbol, autoImport = true)
            }.toList()
    }

    fun qualifiedTypes(
        analysis: MCFPPDocumentAnalysis, position: Position, prefix: MCFPPWorkspaceView.NamespacePrefix,
        targetNamespace: String, candidates: List<MCFPPSymbol>, localTypes: Set<String>,
        completion: (MCFPPSymbol, Boolean) -> CompletionItem,
    ): List<CompletionItem> {
        val visibleOwners = workspace.visibleGlobalSymbolsForDocument(analysis).asSequence()
            .filter { it.topLevel && it.kind in TYPE_DEFINITION_SYMBOL_KINDS && workspace.isAccessibleByOriginalName(analysis, it) }
            .groupBy { it.name }
        val aliases = analysis.imports.filter { it.importedName != "*" && it.alias != null }
        val end = escapedIdentifierRange(analysis.line(position.line), position.character)
            ?.let { Position(position.line, it.last + 1) } ?: position
        val start = Position(position.line, prefix.start)
        return candidates.map { symbol ->
            val alias = aliases.firstOrNull { it.namespace == targetNamespace && it.importedName == symbol.name }?.alias
            val short = alias ?: symbol.name
            val needsImport = alias == null && !workspace.isAccessibleByOriginalName(analysis, symbol)
            val item = completion(symbol, needsImport)
            val conflict = short in localTypes ||
                visibleOwners[short].orEmpty().any { namespace(it) != targetNamespace || it.name != symbol.name } ||
                aliases.any { it.alias == short && (it.namespace != targetNamespace || it.importedName != symbol.name) }
            if (conflict) return@map item
            val target = "${ImportCompletionSite.sourcePath(targetNamespace)}:${IdentifierSyntax.sourceSpelling(symbol.name)}"
            if (needsImport) {
                val header = importHeader(analysis, target)
                if (header.position == start) return@map item
                item.additionalTextEdits = listOf(header.insert(target))
            }
            item.filterText = "${prefix.spelling}:${IdentifierSyntax.sourceSpelling(symbol.name)}"
            item.textEdit = Either.forLeft(TextEdit(Range(start, end), IdentifierSyntax.sourceSpelling(short)))
            item
        }
    }

    private fun namespace(symbol: MCFPPSymbol): String? = symbol.namespaceName ?: workspace.namespaceForUri(symbol.uri)

    private fun importable(symbol: MCFPPSymbol): Boolean = symbol.topLevel && IdentifierSyntax.isRepresentable(symbol.name) &&
        (symbol.kind in TYPE_DEFINITION_SYMBOL_KINDS || symbol.kind == SymbolKind.Function)

    private data class Header(val position: Position, val prefix: String, val newline: String) {
        fun insert(target: String) = TextEdit(Range(position, position), "${prefix}import $target$newline")
    }

    private fun importHeader(analysis: MCFPPDocumentAnalysis, target: String): Header {
        val newline = if ("\r\n" in analysis.text) "\r\n" else "\n"
        val firstConditional = analysis.versionDirectives.firstOrNull()?.start?.line ?: Int.MAX_VALUE
        val unit = analysis.completionHeader ?: analysis.compilationUnit ?: return Header(Position(0, 0), "", newline)
        val imports = unit.importDeclaration().filter { it.stop != null && it.stop.line - 1 < firstConditional }
        val last = imports.lastOrNull()?.stop ?: unit.namespaceDeclaration()?.stop?.takeIf { it.line - 1 < firstConditional }
            ?: return Header(Position(0, 0), "", newline)
        var following = last.line
        var before: Position? = null
        for (entry in imports.asReversed()) {
            val line = entry.start.line - 1
            val source = analysis.line(line)
            val tail = source.drop(entry.stop.charPositionInLine + entry.stop.text.length).trim()
            if (entry.start.line != entry.stop.line || tail !in setOf("", ";") ||
                source.take(entry.start.charPositionInLine).isNotBlank() ||
                (line + 1 until following).any { analysis.line(it).isNotBlank() }) break
            // Leave comments attached to their import.
            if (line > 0 && analysis.line(line - 1).trim().let { it.startsWith("//") || it.endsWith("*/") }) break
            if (entry.importType().text > target) before = Position(line, 0)
            following = line
        }
        if (before != null) return Header(before, "", newline)
        val line = last.line - 1
        val column = last.charPositionInLine + last.text.length
        val rest = analysis.line(line).drop(column).trimStart()
        val tail = rest.removePrefix(";").trimStart()
        if (tail.isNotBlank() && !tail.startsWith("//")) {
            if (rest.startsWith(';')) return Header(Position(line, analysis.line(line).indexOf(';', column) + 1), newline, newline)
            return Header(Position(line, column), ";$newline", newline)
        }
        val end = MCFPPTextChanges.positionToOffset(analysis.text, Position(line, column))
        if (analysis.text.indexOf('\n', end) >= 0) return Header(Position(line + 1, 0), "", newline)
        return Header(Position(line, analysis.line(line).length), newline, newline)
    }

}
