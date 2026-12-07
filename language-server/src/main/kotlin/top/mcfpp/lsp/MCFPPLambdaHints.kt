package top.mcfpp.lsp

import org.eclipse.lsp4j.InlayHint
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import top.mcfpp.antlr.mcfppParser as P
import top.mcfpp.antlr.mcfppParserBaseVisitor
import top.mcfpp.syntax.IdentifierSyntax

internal fun MCFPPDocumentAnalysis.filterCallbackReceiver(symbol: MCFPPSymbol): Pair<Int, String>? {
    if (!symbol.isParameter) return null
    val scope = scopeRegions.firstOrNull { it.id == symbol.enclosingFunctionScopeId && it.name == "lambda" } ?: return null
    val call = referenceOccurrencesByName["filter"].orEmpty().firstOrNull {
        it.normalArgumentRanges.singleOrNull()?.let { argument -> containsPosition(argument, scope.range.start) } == true
    } ?: return null
    val receiver = receiverBefore(call.range.end) ?: return null
    val offset = MCFPPTextChanges.positionToOffset(analysisText, call.range.start)
    return analysisText.lastIndexOf(receiver, offset).takeIf { it >= 0 }?.let { it to receiver }
}

internal fun collectUntypedLambdas(tree: P.CompilationUnitContext?): List<P.InlineLambdaContext> = buildList {
    if (tree == null) return@buildList
    object : mcfppParserBaseVisitor<Unit>() {
        override fun visitInlineLambda(ctx: P.InlineLambdaContext) {
            if (ctx.lambdaParameterList()?.lambdaParameter()?.any { it.type() == null } == true) add(ctx)
            super.visitInlineLambda(ctx)
        }
    }.visit(tree)
}

internal fun indexCallbackArguments(analysis: MCFPPDocumentAnalysis): Map<Position, Pair<MCFPPReferenceOccurrence, Int>> = buildMap {
    for (occurrences in analysis.referenceOccurrencesByName.values) for (call in occurrences) {
        call.normalArgumentRanges.forEachIndexed { index, argument ->
            if (call.normalArguments.getOrNull(index)?.trimStart()?.startsWith('{') == true) {
                put(argument.start, call to index)
            }
        }
    }
}

internal fun MCFPPDocumentAnalysis.callbackParameterType(
    symbol: MCFPPSymbol,
    receiverType: (String, Int) -> String?,
    member: (String, String, Position) -> MCFPPSymbol?,
): String? {
    if (!symbol.isParameter) return null
    referenceReadReceiver(symbol)?.let { (offset, receiver) -> return receiverType(receiver, offset)?.nbtReferenceValue() }
    filterCallbackReceiver(symbol)?.let { (offset, receiver) -> return filterElementType(receiverType(receiver, offset)) }
    val scope = scopeById(symbol.enclosingFunctionScopeId)?.takeIf { it.name == "lambda" || symbol.hasProvisionalCallbackType } ?: return null
    val (call, index) = callbackArgumentSites[scope.range.start] ?: return null
    val receiver = receiverBefore(call.range.start) ?: return null
    val callOffset = MCFPPTextChanges.positionToOffset(analysisText, call.range.start)
    val offset = analysisText.lastIndexOf(receiver, callOffset).takeIf { it >= 0 } ?: return null
    val owner = receiverType(receiver, offset) ?: return null
    val parameters = member(owner, call.name, call.range.start)?.parameters?.filterNot { it.isReadOnly } ?: return null
    if (parameters.size != call.normalArguments.size) return null
    val callback = parameters[index].takeIf { it.macroMode == top.mcfpp.library.model.MacroParameterMode.INLINE } ?: return null
    val inputs = MCFPPValueMembers.callbackSignature(callback.typeName)?.first.orEmpty()
    val formals = parametersByScope[scope.id].orEmpty()
    return inputs.takeIf { it.size == formals.size }?.getOrNull(formals.indexOfFirst { it.selectionRange == symbol.selectionRange })
}

internal fun lambdaParameterHints(
    analysis: MCFPPDocumentAnalysis, range: Range,
    resolveCall: (MCFPPReferenceOccurrence) -> MCFPPSymbol?,
    renderTypeHint: (Position, String) -> InlayHint,
): List<InlayHint> {
    fun inputs(lambda: P.InlineLambdaContext): List<String>? {
        val field = generateSequence(lambda.parent) { it.parent }
            .takeWhile { it !is P.InlineLambdaContext }.filterIsInstance<P.FieldDeclarationContext>().firstOrNull()
        if (field != null && directInlineLambda(field.expression()) === lambda) {
            field.type()?.typeBody()?.functionType()?.let { signature -> return signature.type().map { it.text } }
        }
        val start = Position(lambda.start.line - 1, lambda.start.charPositionInLine)
        val (call, index) = analysis.callbackArgumentSites[start] ?: return null
        val target = resolveCall(call) ?: return null
        val parameter = target.parameters.filterNot { it.isReadOnly }.getOrNull(index) ?: return null
        return MCFPPValueMembers.callbackSignature(parameter.typeName)?.first
    }
    return buildList {
        for (lambda in analysis.lambdasWithInferredParameters) {
            val expected by lazy { inputs(lambda) }
            val parameters = lambda.lambdaParameterList().lambdaParameter()
            parameters.forEachIndexed { index, param ->
                if (param.type() != null) return@forEachIndexed
                val token = param.Identifier()?.symbol ?: return@forEachIndexed
                val start = Position(token.line - 1, token.charPositionInLine)
                val name = IdentifierSyntax.canonicalName(token.text)
                val symbol = analysis.declarationsByName[name]?.firstOrNull { it.isParameter && it.range.start == start }
                    ?: return@forEachIndexed
                if (!containsPosition(range, symbol.selectionRange.end)) return@forEachIndexed
                val type = symbol.typeName.takeUnless { symbol.hasProvisionalCallbackType }
                    ?: expected?.takeIf { it.size == parameters.size }?.get(index) ?: symbol.typeName
                if (type != null && type != "?") add(renderTypeHint(symbol.selectionRange.end, type))
            }
        }
    }
}
