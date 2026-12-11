package top.mcfpp.lsp

import org.antlr.v4.runtime.ParserRuleContext
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.Range
import top.mcfpp.antlr.mcfppParser as P
import top.mcfpp.antlr.mcfppParserBaseVisitor
import top.mcfpp.library.model.MacroParameterMode

internal fun indexedCallDiagnostics(
    document: MCFPPDocumentAnalysis,
    resolve: (MCFPPReferenceOccurrence) -> MCFPPSymbol?,
    assignable: (String?, String?) -> Boolean,
    infer: (P.ExpressionContext) -> String?,
    callbackType: (ParserRuleContext?, String, List<String>) -> String?,
): List<Diagnostic> = buildList {
    fun report(range: Range, message: String) = add(Diagnostic(range, message, DiagnosticSeverity.Error, "mcfpp"))
    for (name in MCFPPValueMembers.checkedCallNames) {
        for (call in document.referenceOccurrencesByName[name].orEmpty().filter { it.isCall }) {
            val symbol = resolve(call)?.takeIf { it.validateInlineCallbacks } ?: continue
            if (call.readOnlyArguments.isNotEmpty() && symbol.parameters.none { it.isReadOnly })
                report(call.range, "`$name` does not accept read-only arguments")
            val parameters = symbol.parameters.filterNot { it.isReadOnly }
            val unknown = call.normalArgumentNames.mapIndexedNotNull { index, argument ->
                if (argument == null || parameters.any { it.name == argument }) return@mapIndexedNotNull null
                val range = call.normalArgumentRanges[index]
                add(unknownArgument(document, document.argumentAt(range.start, call.normalArguments[index]), range, argument, name, parameters))
                index
            }
            val required = parameters.count { !it.hasDefault }
            if (call.normalArguments.size !in required..parameters.size) {
                val count = if (required == parameters.size) "$required" else "$required..${parameters.size}"
                if (unknown.isEmpty()) report(call.range, "Argument count mismatch for `$name`: expected $count, found ${call.normalArguments.size}")
                continue
            }
            call.normalArguments.zip(parameters).forEachIndexed { index, (source, parameter) ->
                if (index in unknown) return@forEachIndexed
                val range = call.normalArgumentRanges[index]
                val argumentName = call.normalArgumentNames.getOrNull(index)
                if (argumentName != null && argumentName != parameter.name) {
                    report(range, "`$name` expects arguments in this order: ${parameters.joinToString { it.name.orEmpty() }}")
                    return@forEachIndexed
                }
                val node = document.argumentAt(range.start, source)
                val expected = parameter.typeName
                val signature = MCFPPValueMembers.callbackSignature(expected)
                if (parameter.macroMode == MacroParameterMode.INLINE && signature != null) {
                    val callback = directInlineLambda(node) ?: MCFPPBuiltinCallInference.parseCallback(source)
                    if (callback == null) {
                        report(range, "Parameter `${parameter.name}` of `$name` requires a direct inline lambda")
                    } else {
                        val actual = if (symbol.callbackRequiresValue) callbackType(node, source, signature.first)
                            ?.let(MCFPPValueMembers::callbackSignature)?.second else null
                        validateIndexedCallback(callback, signature, symbol.callbackRequiresValue, actual, assignable)?.let {
                            report(range, "`$name` $it")
                        }
                    }
                } else {
                    val actual = (node as? P.ExpressionContext)?.let(infer)
                    if (!assignable(expected, actual))
                        report(range, "Argument type mismatch for `$name` at ${argumentDescription(parameter, index)} " +
                            "(expected `$expected`, found `${MCFPPLiteralTypes.diagnosticType(expected, actual)}`)")
                }
            }
        }
    }
}

private fun validateIndexedCallback(
    callback: P.InlineLambdaContext,
    signature: Pair<List<String>, String>,
    requiresValue: Boolean,
    actual: String?,
    assignable: (String?, String?) -> Boolean,
): String? {
    val (inputs, expected) = signature
    val formals = callback.lambdaParameterList()?.lambdaParameter()
    if (formals != null && formals.size != inputs.size)
        return "expects an inline callback with ${inputs.size} parameters, found ${formals.size}"
    if (formals == null && inputs.size > 1)
        return "expects an inline callback with ${inputs.size} explicit parameters"
    for ((formal, input) in formals.orEmpty().zip(inputs)) {
        val type = formal.type()?.text ?: continue
        if (!assignable(type, input)) return "passes `$input` to callback parameter `${formal.Identifier().text}`, found `$type`"
    }
    if (requiresValue && actual == "void") return "requires the callback to return a value"
    if (expected == "void" && !requiresValue) {
        var explicitValue = false
        object : mcfppParserBaseVisitor<Unit>() {
            override fun visitInlineLambda(ctx: P.InlineLambdaContext) = Unit
            override fun visitReturnStatement(ctx: P.ReturnStatementContext) { explicitValue = explicitValue || ctx.expression() != null }
        }.visit(callback.lambdaBody())
        if (explicitValue) return "requires a void callback"
    }
    return null
}
