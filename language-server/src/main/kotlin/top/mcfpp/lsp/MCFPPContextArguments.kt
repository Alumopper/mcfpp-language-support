package top.mcfpp.lsp

import org.antlr.v4.runtime.ParserRuleContext
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import top.mcfpp.antlr.mcfppParser
import top.mcfpp.language.ContextBuiltins
import top.mcfpp.syntax.ContextCandidates

internal fun validateContextArguments(
    document: MCFPPDocumentAnalysis,
    position: Position,
    call: Range,
    target: MCFPPSymbol,
    names: List<String?>,
    arguments: List<ParserRuleContext>,
    provided: List<Pair<Position, List<Pair<String, String?>>>>,
    expressionType: (mcfppParser.ExpressionContext?) -> String?,
    range: (ParserRuleContext) -> Range,
): List<Diagnostic> = buildList {
    fun report(at: Range, detail: String, code: String) {
        add(Diagnostic(at, detail, DiagnosticSeverity.Error, "mcfpp").apply { setCode("mcfpp.context.$code") })
    }
    val explicit = linkedMapOf<String, Int>()
    for ((index, name) in names.withIndex()) {
        if (name == null) continue
        if (target.contextParameters.none { it.name == name } && target.parameters.none { it.name == name }) {
            report(range(arguments[index]), "Unknown named argument `$name`", "unknown")
        } else if (explicit.putIfAbsent(name, index) != null && target.contextParameters.any { it.name == name }) {
            report(range(arguments[index]), "Duplicate context argument `$name`", "duplicate")
        }
    }
    val layers by lazy {
        val lexical = document.symbols.filter {
            it.isContextProvider && document.isScopeVisible(it.enclosingFunctionScopeId, position)
        }.groupBy { it.enclosingFunctionScopeId }.map { (scope, values) ->
            val start = document.scopeRegions.firstOrNull { it.id == scope }?.range?.start ?: Position(0, 0)
            start to values.map { symbolIdentityKey(it) to it.typeName }
        }
        (lexical + provided).sortedWith(compareBy({ it.first.line }, { it.first.character })).map { it.second }
    }
    for (dependency in target.contextParameters) {
        val expected = dependency.typeName
        val name = dependency.name
        val index = explicit[name]
        if (index != null) {
            val actual = expressionType(arguments[index] as? mcfppParser.ExpressionContext)
            if (actual != null && !ContextBuiltins.isSubtype(actual, expected)) {
                report(range(arguments[index]), "Context `$name` requires `$expected`, found `$actual`", "type")
            }
            continue
        }
        val matches = ContextCandidates.nearest(layers, { (_, type) ->
            type != null && ContextBuiltins.isSubtype(type, expected)
        }, { it.first })
        when (matches.size) {
            0 -> report(call, "Missing context `$name: $expected`", "missing")
            1 -> Unit
            else -> report(call, "Ambiguous context `$name: $expected`; use a named context argument", "ambiguous")
        }
    }
}
