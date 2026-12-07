package top.mcfpp.lsp

import top.mcfpp.language.EntityBuiltins
import top.mcfpp.language.MemberExpressions
import top.mcfpp.antlr.mcfppParser
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.SymbolKind

private fun String.addressArgument(owner: String): String? =
    substringBefore('<').substringAfterLast(':').trim().takeIf { it == owner && endsWith('>') }
        ?.let { substringAfter('<').dropLast(1).trim().takeIf(String::isNotEmpty) }

internal fun String.nbtReferenceValue(): String? = addressArgument("NBTRef")

internal fun String.nbtAddressSchema(): String? = addressArgument("NBTView") ?: nbtReferenceValue()

internal fun MCFPPWorkspaceView.nbtTypeArgumentDiagnostics(document: MCFPPDocumentAnalysis): List<Diagnostic> =
    listOf("path", "view").flatMap { name ->
        document.referenceOccurrencesByName[name].orEmpty().mapNotNull { occurrence ->
            if (!occurrence.isCall || occurrence.readOnlyArguments.size == 1) return@mapNotNull null
            val receiver = document.receiverBefore(occurrence.range.end) ?: return@mapNotNull null
            val type = calls.resolveReceiverTypeAt(document, receiver, occurrence.range.start) ?: return@mapNotNull null
            if (type.nbtAddressSchema() == null) return@mapNotNull null
            Diagnostic(occurrence.range, "`$name` requires one type argument", DiagnosticSeverity.Error, "mcfpp")
        }
    }

internal fun datResult(owner: String?, call: mcfppParser.FunctionCallContext, expected: String? = null,
                       declaredView: () -> String?): String? {
    if (!top.mcfpp.language.NbtBuiltins.isDatHost(owner) ||
        call.namespaceID().text != "dat" || call.callArgumentNodes().isNotEmpty()) return null
    val name = EntityBuiltins.simple(owner)
    val fallback = if (name == "Storage" || name == "BlockRef") "NBTView<nbt>" else
        declaredView()?.takeUnless { it == "NBTView<S>" } ?: "NBTView<mcfpp.minecraft.entity:EntityData>"
    val explicit = call.arguments().readOnlyArgs()?.expressionList()?.expression().orEmpty().map { it.text }
    return top.mcfpp.language.NbtBuiltins.datType(owner, explicit, expected, fallback)
}

internal fun MCFPPSymbol.isValueMemberOn(owner: String): Boolean =
    owner.nbtAddressSchema() == null || kind == SymbolKind.Field || kind == SymbolKind.Property

internal fun MCFPPSymbol.isEntitySchemaSymbol(): Boolean =
    isStdlib && namespaceName == "mcfpp.minecraft.entity"

internal fun mcfppParser.TemplateFieldDeclarationContext.isAddressableField(): Boolean {
    if (CONST() != null) return false
    val property = accessor() ?: return true
    val getter = property.getter() ?: return false
    val setter = property.setter() ?: return false
    return getter.curlBlock() == null && getter.javaRefer() == null && getter.expression() == null &&
        setter.curlBlock() == null && setter.javaRefer() == null && setter.expression() == null
}

internal fun mcfppParser.VarWithSelectorContext.isAddressProjection(receiver: () -> String?): Boolean {
    val member = selector().lastOrNull()
    if (member != null) {
        val variable = member.`var`()?.varWithSuffix()
        if (variable?.identifierSuffix().orEmpty().isNotEmpty()) return true
        return (variable != null || member.memberKeyword() != null && member.arguments() == null && member.inlineLambda() == null) &&
            receiver()?.removeSuffix("?")?.nbtAddressSchema() != null
    }
    return jvmAccessExpression()?.propertyOperator()?.primary()?.`var`()
        ?.varWithSuffix()?.identifierSuffix().orEmpty().isNotEmpty()
}

internal fun MCFPPWorkspaceView.entityDataView(analysis: MCFPPDocumentAnalysis, kind: String?): String =
    "NBTView<${EntityBuiltins.nbtSchema(kind) { templateSchema(analysis).fields(it) != null }}>"

internal fun String.assignmentValueType(target: mcfppParser.VarWithSelectorContext, receiver: () -> String?): String =
    if (nbtReferenceValue() != null && target.isAddressProjection(receiver)) nbtReferenceValue() ?: this else this

internal fun MCFPPDocumentAnalysis.referenceReadReceiver(symbol: MCFPPSymbol): Pair<Int, String>? {
    if (!symbol.isParameter) return null
    val scope = scopeRegions.firstOrNull { it.id == symbol.enclosingFunctionScopeId && it.name == "lambda" } ?: return null
    val offset = MCFPPTextChanges.positionToOffset(analysisText, scope.range.start)
    return MemberExpressions.tryReadReceiver(analysisText, offset)?.let { offset to it }
}
