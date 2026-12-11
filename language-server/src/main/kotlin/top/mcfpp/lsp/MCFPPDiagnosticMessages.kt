package top.mcfpp.lsp

import org.antlr.v4.runtime.ParserRuleContext
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.Range
import top.mcfpp.antlr.mcfppParser as P
import top.mcfpp.language.ReferenceDiagnostics

internal fun unresolvedMember(range: Range, message: String): Diagnostic =
    Diagnostic(range, message, DiagnosticSeverity.Error, "mcfpp").apply { setCode(ReferenceDiagnostics.UNKNOWN_MEMBER) }

internal fun unknownArgument(
    document: MCFPPDocumentAnalysis, expression: ParserRuleContext?, fallbackRange: Range,
    name: String, function: String, parameters: List<MCFPPFunctionParameter>
): Diagnostic {
    val token = (expression?.parent as? P.CallArgumentContext)?.Identifier()?.symbol?.takeIf { it.tokenIndex >= 0 }
    val range = token?.let { document.positions.range(document.positions.span(it)) }
    val names = parameters.mapNotNull { it.name }
    val hint = if (names.isEmpty()) "`$function` has no named parameters." else
        "Available parameters: ${names.joinToString { "`$it`" }}."
    return Diagnostic(range ?: fallbackRange,
        "Unknown argument `$name` for `$function`. $hint", DiagnosticSeverity.Error, "mcfpp")
        .apply { if (range != null) setCode(ReferenceDiagnostics.UNKNOWN_ARGUMENT) }
}

internal fun argumentDescription(parameter: MCFPPFunctionParameter, index: Int): String =
    parameter.name?.let { "parameter `$it`" } ?: "argument ${index + 1}"

internal fun typeMismatchDiagnostic(range: Range, expectedType: String?, actualType: String?, subject: String): Diagnostic =
    Diagnostic(range,
        "Type mismatch for `$subject`: expected `${expectedType ?: "unknown"}`, found `${MCFPPLiteralTypes.diagnosticType(expectedType ?: "unknown", actualType)}`",
        DiagnosticSeverity.Error, "mcfpp")
