package top.mcfpp.lsp

import org.eclipse.lsp4j.Position
import top.mcfpp.language.EntityBuiltins
import top.mcfpp.language.MemberExpressions

private val entityContextEntry = Regex("\\.\\s*(?:withEntityCtx|forEach|forEachAt)\\s*(?:\\(\\s*\\))?\\s*$")

internal fun MCFPPWorkspaceView.contextExecutorType(
    analysis: MCFPPDocumentAnalysis,
    receiver: String,
    position: Position,
): String? {
    val name = sourceIdentifier(receiver.trim()) ?: return null
    val provider = resolveLocalSymbol(analysis, name, position)?.takeIf { it.isContextProvider } ?: return null
    val scope = analysis.scopeRegions.firstOrNull { it.id == provider.enclosingFunctionScopeId && it.name.startsWith("context:") }
        ?: return null
    val source = analysis.analysisText
    val offset = MCFPPTextChanges.positionToOffset(source, scope.range.start)
    val call = entityContextEntry.find(source.subSequence(0, offset)) ?: return null
    val entity = MemberExpressions.receiverBefore(source, call.range.first) ?: return null
    return calls.resolveReceiverTypeAt(analysis, entity, scope.range.start)
        ?.takeIf { EntityBuiltins.isEntity(it) || MCFPPEntityTemplates.isReference(it) }
}
