package top.mcfpp.lsp

import org.antlr.v4.runtime.ParserRuleContext
import org.antlr.v4.runtime.tree.ParseTree
import top.mcfpp.antlr.mcfppParser as P
import top.mcfpp.language.StructuralTypes
import top.mcfpp.syntax.IdentifierSyntax
import top.mcfpp.syntax.LambdaBodySyntax

internal fun declaredFunctionResult(part: P.FunctionDeclarationPartContext?): String? =
    if (part?.typePredicate() != null) "bool" else part?.functionReturnType()?.text

data class MCFPPTypePredicate(val parameter: String, val target: String)
data class MCFPPPredicateComparison(val parameter: String, val path: List<String>, val literal: String, val equal: Boolean)

internal object MCFPPTypePredicates {
    fun declared(syntax: P.TypePredicateContext?): MCFPPTypePredicate? {
        val subject = syntax?.Identifier()?.text ?: return null
        return syntax.type()?.text?.takeIf(String::isNotEmpty)?.let {
            MCFPPTypePredicate(IdentifierSyntax.canonicalName(subject), it)
        }
    }

    fun comparison(expression: P.ExpressionContext?): MCFPPPredicateComparison? = comparison(expression, false)

    fun inferredSource(owner: ParserRuleContext, returnType: String?, parameters: List<MCFPPFunctionParameter>): MCFPPPredicateComparison? {
        if (returnType != "bool") return null
        val returned = owner.getRuleContext(P.CurlBlockContext::class.java, 0)
            ?.statement()?.singleOrNull()?.returnStatement()?.expression()
        return comparison(returned)?.takeIf { proof -> parameters.any { !it.isReadOnly && it.name == proof.parameter } }
    }

    fun lambda(callback: P.InlineLambdaContext): Pair<String, MCFPPPredicateComparison>? {
        val parameters = callback.lambdaParameterList()?.lambdaParameter()
        val parameter = if (parameters == null) "it"
            else parameters.singleOrNull()?.Identifier()?.text?.let(IdentifierSyntax::canonicalName) ?: return null
        val body = callback.lambdaBody() ?: return null
        val statements = LambdaBodySyntax.statements(body)
        val tail = LambdaBodySyntax.tail(body)
        val expression = if (statements.isEmpty()) tail
            else if (tail == null) statements.singleOrNull()?.returnStatement()?.expression() else null
        return comparison(expression)?.takeIf { it.parameter == parameter }?.let { parameter to it }
    }

    private fun comparison(expression: ParseTree?, negated: Boolean): MCFPPPredicateComparison? {
        val unary = single<P.UnaryExpressionContext>(expression)
        if (unary?.EXCL() != null) return comparison(unary.unaryExpression(), !negated)
        val syntax = single<P.EqualityExpressionContext>(expression) ?: return null
        val equal = when (syntax.op.singleOrNull()?.text) { "==" -> !negated; "!=" -> negated; else -> return null }
        val operands = syntax.relationalExpression().takeIf { it.size == 2 } ?: return null
        return comparison(operands[0], operands[1], equal) ?: comparison(operands[1], operands[0], equal)
    }

    private fun comparison(subject: ParserRuleContext, value: ParserRuleContext, equal: Boolean): MCFPPPredicateComparison? {
        val literal = MCFPPLiteralTypes.valueScalar(value.text) ?: return null
        if (literal.primitive == "float" || literal.primitive == "double" && literal.canonical.dropLast(1).toDoubleOrNull() == 0.0)
            return null
        val selection = single<P.VarWithSelectorContext>(subject) ?: return null
        val base = single<P.VarWithSuffixContext>(selection.jvmAccessExpression())
            ?.takeIf { it.identifierSuffix().isEmpty() }?.Identifier()?.text ?: return null
        val path = selection.selector().map { part ->
            if (part.dot?.type != P.DOT) return null
            part.`var`()?.varWithSuffix()?.takeIf { it.identifierSuffix().isEmpty() }
                ?.Identifier()?.text?.let(IdentifierSyntax::canonicalName) ?: return null
        }
        return MCFPPPredicateComparison(IdentifierSyntax.canonicalName(base), path, literal.canonical, equal)
    }

    fun infer(comparison: MCFPPPredicateComparison, type: String, field: (String, String) -> String?): MCFPPTypePredicate? {
        val literal = MCFPPLiteralTypes.scalar(comparison.literal) ?: return null
        val alternatives = alternatives(type)
        val matching = mutableListOf<String>()
        for (alternative in alternatives) {
            var selected = alternative
            for (part in comparison.path) selected = field(selected, part)?.takeUnless { it.endsWith('?') } ?: return null
            val values = alternatives(selected).map { MCFPPLiteralTypes.scalar(it) }
            if (values.any { it == null }) {
                if (comparison.path.isNotEmpty() || selected != literal.primitive) return null
                if (comparison.equal) matching += literal.canonical
                else if (selected == "bool") matching += (literal.canonical == "false").toString()
                else return null
                continue
            }
            if (values.any { it?.primitive != literal.primitive }) return null
            val retained = values.filterNotNull().filter { (it == literal) == comparison.equal }
            if (comparison.path.isEmpty()) matching += retained.map { it.canonical }
            else if (retained.size == values.size) matching += alternative
            else if (retained.isNotEmpty()) return null
        }
        val target = MCFPPLiteralTypes.formatUnion(matching.distinct()) ?: return null
        return MCFPPTypePredicate(comparison.parameter, target).takeIf { matching.toSet() != alternatives.toSet() }
    }

    fun alternatives(type: String): List<String> = MCFPPLiteralTypes.union(type).ifEmpty { listOf(type.trim()) }

    fun sameType(left: String, right: String): Boolean = StructuralTypes.compact(left) == StructuralTypes.compact(right)

    internal inline fun <reified T : ParserRuleContext> single(expression: ParseTree?): T? {
        var node = expression
        while (node != null) {
            if (node is T) return node
            node = if (node is P.BucketExpressionContext) node.expression()
                else if (node.childCount == 1) node.getChild(0) else null
        }
        return null
    }
}

internal fun functionResult(type: String): String? {
    val text = type.trim().let { if (it.startsWith("context(")) it.substringAfter(')').trim() else it }
    return MCFPPValueMembers.callbackSignature(text)?.second
}
