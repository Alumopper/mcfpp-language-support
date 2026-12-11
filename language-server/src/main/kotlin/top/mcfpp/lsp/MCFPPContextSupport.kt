package top.mcfpp.lsp

import top.mcfpp.antlr.mcfppParser
import org.antlr.v4.runtime.ParserRuleContext
import org.antlr.v4.runtime.tree.ParseTree

internal fun MCFPPDocumentAnalysis.callOccurrence(
    token: org.antlr.v4.runtime.Token, qualifier: String?,
    readonly: List<ParserRuleContext>, normal: List<ParserRuleContext>,
    tokenRange: (org.antlr.v4.runtime.Token) -> org.eclipse.lsp4j.Range,
    contextRange: (ParserRuleContext) -> org.eclipse.lsp4j.Range,
): MCFPPReferenceOccurrence {
    val range = tokenRange(token)
    return MCFPPReferenceOccurrence(top.mcfpp.syntax.IdentifierSyntax.canonicalName(token.text), range,
        enclosingTypeScopeId = innermostTypeScope(range.start)?.id,
        enclosingFunctionScopeId = innermostFunctionScope(range.start)?.id, isCall = true,
        namespaceQualifier = qualifier, readOnlyArguments = readonly.map { it.text },
        normalArguments = normal.map { it.sourceText() }, readOnlyArgumentRanges = readonly.map(contextRange),
        normalArgumentRanges = normal.map(contextRange))
}

internal val implicitLambdaParameterUse = Regex("\\bit\\b")

internal fun scoreArithmeticType(operands: List<String>): String? =
    "int".takeIf { "ScoreRef" in operands && operands.all { it == "ScoreRef" || it == "int" } }

internal fun mcfppParser.InlineLambdaContext.declaredLambdaResult(): String? =
    generateSequence(parent) { it.parent }
        .takeWhile { it !is mcfppParser.InlineLambdaContext && it !is mcfppParser.CurlBlockContext }
        .filterIsInstance<mcfppParser.FieldDeclarationContext>().firstOrNull()
        ?.type()?.typeBody()?.functionType()?.functionReturnType()?.text

internal fun mcfppParser.NormalArgsContext?.argumentExpressions(): List<mcfppParser.ExpressionContext> =
    this?.callArgumentList()?.callArgument()?.mapNotNull { it.expression() }.orEmpty()

internal fun mcfppParser.NormalArgsContext?.argumentNames(): List<String?> =
    this?.callArgumentList()?.callArgument()?.filter { it.expression() != null }
        ?.map { it.Identifier()?.text }.orEmpty()

internal fun mcfppParser.NormalArgsContext?.argumentNodes(): List<ParserRuleContext> =
    argumentExpressions()

internal fun mcfppParser.NormalArgsContext?.argumentNodeNames(): List<String?> =
    argumentNames()

internal fun mcfppParser.FunctionCallContext?.trailingLambda(): mcfppParser.InlineLambdaContext? {
    if (this == null) return null
    (parent as? mcfppParser.LambdaCallExpressionContext)?.let { if (it.functionCall() === this) return it.inlineLambda() }
    return (parent?.parent as? mcfppParser.SelectorContext)?.trailingLambda()
}

internal fun mcfppParser.SelectorContext.trailingLambda(): mcfppParser.InlineLambdaContext? {
    inlineLambda()?.let { return it }
    val chain = parent as? mcfppParser.LambdaCallExpressionContext ?: return null
    val callback = chain.inlineLambda() ?: return null
    return callback.takeIf { chain.selector().lastOrNull { s -> s.stop.tokenIndex < callback.start.tokenIndex } === this }
}

internal fun mcfppParser.FunctionCallContext?.callArgumentNodes(): List<ParserRuleContext> =
    this?.arguments()?.normalArgs().argumentNodes() + listOfNotNull(trailingLambda())

internal fun ParseTree.bareCallLambda(): mcfppParser.InlineLambdaContext? {
    val call = parent as? mcfppParser.LambdaCallExpressionContext ?: return null
    return call.inlineLambda().takeIf { call.varWithSuffix() === this }
}

internal fun directInlineLambda(start: ParseTree?): mcfppParser.InlineLambdaContext? {
    var node = start
    while (node != null) {
        if (node is mcfppParser.InlineLambdaContext) return node
        node = if (node is mcfppParser.BucketExpressionContext) node.expression()
            else if (node.childCount == 1) node.getChild(0) else null
    }
    return null
}
