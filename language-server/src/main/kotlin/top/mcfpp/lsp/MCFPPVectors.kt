package top.mcfpp.lsp

import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.SymbolKind
import org.antlr.v4.runtime.ParserRuleContext
import top.mcfpp.antlr.mcfppParser as P
import top.mcfpp.language.VectorTypes

internal object MCFPPVectors {
    fun representation(type: String, declarations: List<MCFPPSymbol>): VectorTypes? {
        VectorTypes.parse(type)?.let { return it }
        val name = type.substringAfterLast(':')
        val namespace = type.substringBeforeLast(':', "")
        val backing = declarations.firstOrNull {
            it.topLevel && it.kind == SymbolKind.Class && it.name == name &&
                (namespace.isEmpty() || namespace == it.namespaceName)
        }?.detail ?: return null
        return VectorTypes.parse(backing)
    }

    fun literal(type: String, list: P.NbtListContext?, declarations: List<MCFPPSymbol>,
                infer: (P.ExpressionContext) -> String?): String? {
        val elements = list?.expression() ?: return null
        val vector = representation(type, declarations) ?: return null
        if (elements.size != vector.dimension()) return null
        return type.takeIf { elements.all { element ->
            infer(element)?.let(MCFPPLiteralTypes::widen)?.let(vector::acceptsScalar) != false
        } }
    }

    private fun syntheticRange() = Range(Position(0, 0), Position(0, 0))
    fun constructor(name: String, version: String): MCFPPSymbol? {
        if (!VectorTypes.nativeOperations(version)) return null
        val vector = VectorTypes.parse(name) ?: return null
        return MCFPPSymbol("mcfpp-builtin:/vector", name, SymbolKind.Constructor, syntheticRange(),
            typeName = vector.typeName(), isSynthetic = true, documentation = "Constructs a fixed-size vector from its components.",
            parameters = List(minOf(vector.dimension(), 32)) { MCFPPFunctionParameter("component${it + 1}", vector.component()) })
    }

    fun members(type: String): List<MCFPPSymbol>? {
        VectorTypes.parse(type) ?: return null
        return listOf(MCFPPSymbol("mcfpp-builtin:/vector", "length", SymbolKind.Method, syntheticRange(),
            typeName = "float", receiverType = type, containerName = type, isSynthetic = true,
            documentation = VectorTypes.LENGTH_DOCUMENTATION))
    }

    fun typeError(name: String, version: String): String? {
        val vector = VectorTypes.parse(name) ?: return "Vector dimension must be a positive int"
        return "Floating point vectors require Minecraft 26.3 or later"
            .takeIf { vector.floating() && !VectorTypes.nativeOperations(version) }
    }

    fun callDiagnostics(
        call: P.FunctionCallContext, version: String,
        range: (ParserRuleContext) -> Range, infer: (P.ExpressionContext) -> String?,
    ): List<Diagnostic>? {
        val name = call.namespaceID()?.VecType()?.text ?: return null
        fun error(at: ParserRuleContext, message: String) = Diagnostic(range(at), message, DiagnosticSeverity.Error, "mcfpp")
        typeError(name, version)?.let { return listOf(error(call, it)) }
        if (!VectorTypes.nativeOperations(version)) return listOf(error(call, "Vector constructors require Minecraft 26.3 or later"))
        val vector = VectorTypes.parse(name)!!
        val arguments = call.arguments()
        if (arguments.readOnlyArgs() != null || arguments.normalArgs().callArgumentList() != null)
            return listOf(error(call, "Vector constructors require positional arguments"))
        val elements = arguments.normalArgs().expressionList()?.expression().orEmpty()
        if (elements.size != vector.dimension()) return listOf(error(call, "$name requires ${vector.dimension()} components"))
        return elements.mapNotNull { element ->
            val type = infer(element)?.let(MCFPPLiteralTypes::widen) ?: return@mapNotNull null
            if (vector.acceptsScalar(type)) null else error(element, "Vector component must be '${vector.component()}'")
        }
    }

    fun arithmetic(operands: List<String>, operators: List<org.antlr.v4.runtime.Token>): String? {
        if (operands.size != operators.size + 1) return null
        var result = operands.first()
        for ((index, operator) in operators.withIndex()) result = VectorTypes.binary(operator.text, result, operands[index + 1]) ?: return null
        return result
    }

}
