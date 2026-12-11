package top.mcfpp.lsp

import org.eclipse.lsp4j.CodeAction
import org.eclipse.lsp4j.CodeActionKind
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.WorkspaceEdit
import top.mcfpp.language.CompletionScope
import top.mcfpp.language.ReferenceDiagnostics
import top.mcfpp.syntax.IdentifierSyntax

internal class MCFPPSourceQuickFixes(
    private val workspace: MCFPPWorkspaceView,
    private val document: MCFPPDocumentAnalysis,
) {
    fun action(diagnostic: Diagnostic): CodeAction? = when (diagnostic.code?.left) {
        UNUSED_IMPORT -> removeImport(diagnostic)
        ReferenceDiagnostics.UNDEFINED_SYMBOL -> createDeclaration(diagnostic)
        else -> null
    }

    private fun removeImport(diagnostic: Diagnostic): CodeAction? {
        val range = MCFPPSourceInspections(workspace, document).unusedImports()
            .firstOrNull { it.range == diagnostic.range }?.range ?: return null
        val startLine = document.line(range.start.line)
        val suffix = document.line(range.end.line).drop(range.end.character)
        val delimiter = suffix.takeWhile { it == ' ' || it == '\t' }.length
        val end = if (suffix.getOrNull(delimiter) == ';') range.end.character + delimiter + 1 else range.end.character
        val remaining = document.line(range.end.line).drop(end)
        val removal = if (startLine.take(range.start.character).isBlank() && remaining.isBlank()) {
            val endOfLine = if (range.end.line < document.text.count { it == '\n' })
                Position(range.end.line + 1, 0) else Position(range.end.line, end + remaining.length)
            Range(Position(range.start.line, 0), endOfLine)
        } else Range(range.start, Position(range.end.line, end))
        return quickFix("Remove unused import", diagnostic, TextEdit(removal, ""))
    }

    private fun createDeclaration(diagnostic: Diagnostic): CodeAction? {
        val name = document.wordAt(diagnostic.range.start) ?: return null
        val reference = document.referenceOccurrencesByName[name].orEmpty()
            .find { it.range == diagnostic.range } ?: return null
        if (reference.namespaceQualifier != null || reference.isNamedArgument ||
            document.receiverBefore(reference.range.end) != null ||
            workspace.resolveReferenceOccurrence(document, reference) != null ||
            document.recoveryRanges.any { containsPosition(it, reference.range.start) }) return null
        val sourceName = IdentifierSyntax.sourceSpelling(name)
        val declaration = if (reference.isCall && !reference.hasTrailingLambda) {
            val used = mutableSetOf<String>()
            val readOnly = parameters(reference.readOnlyArguments, reference.readOnlyArgumentRanges, emptyList(), "readOnly", used)
            val normal = parameters(reference.normalArguments, reference.normalArgumentRanges, reference.normalArgumentNames, "arg", used)
            val generic = if (readOnly.isEmpty()) "" else "<${readOnly.joinToString(", ")}>"
            "func $sourceName$generic(${normal.joinToString(", ")})" to "function"
        } else {
            val linePrefix = document.line(reference.range.start.line).take(reference.range.start.character)
            if (reference.isCall || !name.first().isUpperCase() && !CompletionScope.isCallableParameterType(linePrefix)
                && !CompletionScope.isTypeArgumentOrCast(linePrefix) && !linePrefix.trimEnd().endsWith(':')) return null
            "data $sourceName" to "data type"
        }
        val lastLine = document.text.count { it == '\n' }
        val end = Position(lastLine, document.line(lastLine).length)
        val gap = if (document.text.endsWith('\n')) "\n" else "\n\n"
        return quickFix("Create MCFPP ${declaration.second} '$sourceName'", diagnostic,
            TextEdit(Range(end, end), "$gap${declaration.first} {\n}\n"))
    }

    private fun parameters(
        arguments: List<String>, ranges: List<Range>, named: List<String?>, prefix: String, used: MutableSet<String>,
    ): List<String> {
        val explicit = named.filterNotNull().toSet()
        return arguments.zip(ranges).mapIndexed { index, (argument, range) ->
            val given = named.getOrNull(index)
            val expression = if (given == null) argument else argument.substringAfter('=').trimStart()
            val base = given ?: sourceIdentifier(expression)?.takeIf { IdentifierSyntax.sourceSpelling(it) == expression }
                ?: "$prefix${index + 1}"
            var name = base
            var suffix = 2
            while (name in used || given == null && name in explicit) name = "$base${suffix++}"
            used.add(name)
            val type = workspace.calls.inferArgumentType(document, expression, range.start) ?: "any"
            "${IdentifierSyntax.sourceSpelling(name)}: ${MCFPPLiteralTypes.widen(type)}"
        }
    }

    private fun quickFix(title: String, diagnostic: Diagnostic, edit: TextEdit) = CodeAction(title).apply {
        kind = CodeActionKind.QuickFix
        diagnostics = listOf(diagnostic)
        this.edit = WorkspaceEdit(mapOf(document.uri to listOf(edit)))
    }
}
