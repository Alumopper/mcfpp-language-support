package top.mcfpp.lsp

import org.antlr.v4.runtime.Token
import org.antlr.v4.runtime.tree.ErrorNode
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.SymbolKind
import top.mcfpp.antlr.mcfppLexer
import top.mcfpp.syntax.IdentifierSyntax
import top.mcfpp.syntax.SourceParser

private val referenceOperandStart = setOf(mcfppLexer.LPAREN, mcfppLexer.COMMA, mcfppLexer.ASSIGNMENT, mcfppLexer.RETURN)

internal fun removedReferenceDiagnostics(tokens: List<Token>, range: (Token) -> Range): List<Diagnostic> =
    tokens.filter { it.channel == Token.DEFAULT_CHANNEL }.windowed(3).mapNotNull { (before, token, after) ->
        if (token.type != mcfppLexer.Identifier || token.text != "ref" || after.type != mcfppLexer.Identifier ||
            before.type !in referenceOperandStart) return@mapNotNull null
        Diagnostic(range(token),
            "'ref expression' has been removed. Pass a ScoreRef or NBTRef<T> created from an explicit Minecraft address.",
            DiagnosticSeverity.Error, "mcfpp")
    }

internal fun incompleteFunctionNames(uri: String, parsed: SourceParser.Result, known: List<MCFPPSymbol>): List<MCFPPSymbol> {
    if (parsed.problems().isEmpty()) return emptyList()
    val positions = parsed.positions()
    val knownStarts = known.mapTo(mutableSetOf()) { it.range.start }
    return parsed.root().typeDeclaration().mapNotNull { declaration ->
        val context = declaration.declarations() ?: return@mapNotNull null
        if (context.children.orEmpty().none { it is ErrorNode && it.symbol.type == mcfppLexer.FUNCTION }) {
            return@mapNotNull null
        }
        val start = context.start.tokenIndex
        val stop = context.stop?.tokenIndex ?: return@mapNotNull null
        if (start < 0 || stop <= start) return@mapNotNull null
        val tokens = parsed.tokens().subList(start, stop + 1)
        val keyword = tokens.indexOfFirst { it.type == mcfppLexer.FUNCTION }
        if (keyword < 0) return@mapNotNull null
        val name = tokens.drop(keyword + 1).firstOrNull { it.type != mcfppLexer.NL }
            ?.takeIf { it.type == mcfppLexer.Identifier } ?: return@mapNotNull null
        val range = positions.range(positions.span(name))
        if (range.start in knownStarts) return@mapNotNull null
        val span = positions.span(context)
        if (parsed.problems().none { it.affected().start() < span.end() && it.affected().end() >= span.start() }) {
            return@mapNotNull null
        }
        MCFPPSymbol(uri, IdentifierSyntax.canonicalName(name.text), SymbolKind.Function, range,
            fullRange = positions.range(span))
    }
}
