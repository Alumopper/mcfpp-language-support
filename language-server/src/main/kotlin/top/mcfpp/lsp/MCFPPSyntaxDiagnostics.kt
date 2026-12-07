package top.mcfpp.lsp

import org.antlr.v4.runtime.Token
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.Range
import top.mcfpp.antlr.mcfppLexer

private val referenceOperandStart = setOf(mcfppLexer.LPAREN, mcfppLexer.COMMA, mcfppLexer.ASSIGNMENT, mcfppLexer.RETURN)

internal fun removedReferenceDiagnostics(tokens: List<Token>, range: (Token) -> Range): List<Diagnostic> =
    tokens.filter { it.channel == Token.DEFAULT_CHANNEL }.windowed(3).mapNotNull { (before, token, after) ->
        if (token.type != mcfppLexer.Identifier || token.text != "ref" || after.type != mcfppLexer.Identifier ||
            before.type !in referenceOperandStart) return@mapNotNull null
        Diagnostic(range(token),
            "'ref expression' has been removed. Pass a ScoreRef or NBTRef<T> created from an explicit Minecraft address.",
            DiagnosticSeverity.Error, "mcfpp")
    }
