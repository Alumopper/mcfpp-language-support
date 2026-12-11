package top.mcfpp.lsp

import org.eclipse.lsp4j.Hover
import org.eclipse.lsp4j.HoverParams
import org.eclipse.lsp4j.InlayHint
import org.eclipse.lsp4j.InlayHintKind
import org.eclipse.lsp4j.InlayHintParams
import org.eclipse.lsp4j.MarkupContent
import org.eclipse.lsp4j.MarkupKind
import org.eclipse.lsp4j.ParameterInformation
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.SignatureHelp
import org.eclipse.lsp4j.SignatureHelpParams
import org.eclipse.lsp4j.SignatureInformation
import org.eclipse.lsp4j.SymbolKind
import org.eclipse.lsp4j.jsonrpc.messages.Either
import top.mcfpp.language.DocumentationMarkdown
import top.mcfpp.language.McfppDocumentationData

internal class MCFPPHoverAndSignatureHandler(private val workspace: MCFPPWorkspaceView) {
    fun documentation(params: HoverParams, analysis: MCFPPDocumentAnalysis): McfppDocumentationData? {
        workspace.annotations.documentation(analysis, params.position)?.let { return it }
        val symbol = workspace.resolveSymbolAt(params, analysis) ?: return null
        val signature = if (symbol.kind in setOf(SymbolKind.Function, SymbolKind.Method, SymbolKind.Constructor)) {
            buildSignatureLabel(withInferredPredicate(symbol, analysis))
        } else {
            val type = hoverType(symbol, analysis, params.position)
            symbol.name + (type?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: "")
        }
        return McfppDocumentationData(signature, symbol.documentation, symbol.namespaceName, symbol.containerName,
            symbol.receiverType, symbol.detail.takeIf { symbol.kind == SymbolKind.EnumMember })
    }

    fun hover(params: HoverParams, analysis: MCFPPDocumentAnalysis): Hover? {
        workspace.annotations.documentation(analysis, params.position)?.let { annotation ->
            return Hover(MarkupContent(MarkupKind.MARKDOWN, "```mcfpp\n${annotation.signature()}\n```"),
                analysis.wordRange(params.position))
        }
        val symbol = workspace.resolveSymbolAt(params, analysis) ?: return null
        val markdown = buildString {
            if (symbol.kind in setOf(SymbolKind.Function, SymbolKind.Method, SymbolKind.Constructor)) {
                append("```mcfpp\n")
                append(buildSignatureLabel(withInferredPredicate(symbol, analysis)))
                append("\n```")
            } else {
                append(symbol.kind.name.lowercase())
                append(" `")
                append(symbol.name)
                append('`')
                hoverType(symbol, analysis, params.position)?.takeIf { it.isNotBlank() }?.let {
                    append(" : `")
                    append(it)
                    append('`')
                }
            }
            symbol.receiverType?.let {
                append("\n\nReceiver: `")
                append(it)
                append('`')
            }
            symbol.containerName?.takeIf { it.isNotBlank() }?.let {
                append("\n\nContainer: `")
                append(it)
                append('`')
            }
            symbol.documentation?.takeIf { it.isNotBlank() }?.let {
                append("\n\n---\n\n")
                append(DocumentationMarkdown.render(it))
            }
            if (symbol.kind == SymbolKind.EnumMember && symbol.detail != null) append("\n\n`${symbol.detail}`")
        }
        val hover = Hover()
        hover.contents = Either.forRight(MarkupContent(MarkupKind.MARKDOWN, markdown))
        hover.range = analysis.wordRange(params.position) ?: symbol.selectionRange
        return hover
    }

    private fun withInferredPredicate(symbol: MCFPPSymbol, analysis: MCFPPDocumentAnalysis): MCFPPSymbol {
        if (symbol.predicateComparison == null || symbol.typePredicate != null) return symbol
        val owner = if (symbol.uri == analysis.uri) analysis else workspace.allAnalyses()[symbol.uri] ?: analysis
        return symbol.copy(typePredicate = workspace.narrowing(owner).predicate(symbol))
    }

    private fun hoverType(symbol: MCFPPSymbol, analysis: MCFPPDocumentAnalysis, position: Position): String? {
        val owner = if (symbol.uri == analysis.uri) analysis else workspace.allAnalyses()[symbol.uri]
        val start = analysis.wordRange(position)?.start ?: position
        return workspace.narrowedReadType(analysis, symbol, start) ?: symbol.typeName ?: owner?.let { declarationType(it, symbol) }
    }

    fun signatureHelp(params: SignatureHelpParams, analysis: MCFPPDocumentAnalysis): SignatureHelp? {
        workspace.annotations.signatureHelp(analysis, params.position)?.let { return it }
        val resolved = MCFPPCallContextFinder.findCandidates(analysis.text, params.position)
            .firstNotNullOfOrNull { context ->
                val symbols = workspace.calls.resolveCallableSymbols(analysis, context, params.position)
                symbols.takeIf { it.isNotEmpty() }?.let { context to it }
            }
            ?: return null
        val (context, symbols) = resolved
        val arguments = context.parsedArguments(analysis)
        val scored = symbols.map { workspace.calls.instantiate(it, context, analysis, params.position, arguments) }.map { symbol ->
            symbol to workspace.calls.signatureMatchScore(symbol, context, analysis, params.position, arguments)
        }
        val activeSignature = scored.indices.maxByOrNull { scored[it].second } ?: 0
        val signatureInformation = scored.map { (symbol, _) ->
            buildSignatureInformation(symbol, context)
        }
        val activeParameter = signatureInformation.getOrNull(activeSignature)?.activeParameter
        return SignatureHelp(signatureInformation, activeSignature, activeParameter)
    }

    fun inlayHint(params: InlayHintParams, analysis: MCFPPDocumentAnalysis): List<InlayHint> {
        val checker by lazy { workspace.typeChecker(analysis) }
        val typeHints = MCFPPInferredTypeHints(workspace, analysis)
        val targets = mutableMapOf<MCFPPReferenceOccurrence, MCFPPSymbol?>()
        fun target(call: MCFPPReferenceOccurrence): MCFPPSymbol? {
            if (call !in targets) targets[call] = workspace.calls.resolveCallTarget(analysis, call)
            return targets[call]
        }
        val inferredTypeHints = analysis.symbols
            .asSequence()
            .filter { symbol ->
                !symbol.isExternal &&
                    !symbol.isParameter &&
                    symbol.typeName == null &&
                    symbol.kind in setOf(SymbolKind.Variable, SymbolKind.Field) &&
                    containsPosition(params.range, symbol.selectionRange.end)
            }
            .mapNotNull { symbol -> inferredTypeHint(symbol, checker, typeHints) }
        val parameterHints = analysis.referenceOccurrencesByName.values
            .asSequence()
            .flatten()
            .filter { occurrence ->
                occurrence.isCall && (occurrence.normalArgumentRanges.asSequence() + occurrence.readOnlyArgumentRanges)
                    .any { containsPosition(params.range, it.start) }
            }
            .flatMap { occurrence -> parameterInlayHints(target(occurrence), occurrence).asSequence() }
            .filter { hint -> containsPosition(params.range, hint.position) }
        val hints = (inferredTypeHints + lambdaParameterHints(analysis, params.range, ::target, typeHints::at) + parameterHints)
            .distinctBy { hint -> listOf(hint.position.line, hint.position.character, hint.label.toString()).joinToString("|") }
            .sortedWith(compareBy({ it.position.line }, { it.position.character }))
            .toList()
        return hints
    }

    private fun declarationType(analysis: MCFPPDocumentAnalysis, symbol: MCFPPSymbol): String? =
        workspace.typeChecker(analysis).declarationType(symbol)?.replace(")->", ") -> ")

    private fun inferredTypeHint(symbol: MCFPPSymbol, checker: MCFPPTypeChecker, hints: MCFPPInferredTypeHints): InlayHint? {
        if (symbol.initializer == null) return null
        val inferredType = checker.declarationType(symbol)?.replace(")->", ") -> ") ?: return null
        return hints.at(symbol.selectionRange.end, inferredType)
    }

    private fun parameterInlayHints(
        target: MCFPPSymbol?,
        occurrence: MCFPPReferenceOccurrence
    ): List<InlayHint> {
        if (target == null) return emptyList()
        val readOnlyParameters = target.parameters.filter { it.isReadOnly }
        val normalParameters = target.parameters.filterNot { it.isReadOnly }
        return buildList {
            addParameterInlayHints(
                this,
                readOnlyParameters,
                occurrence.readOnlyArguments,
                occurrence.readOnlyArgumentRanges
            )
            addParameterInlayHints(
                this,
                normalParameters,
                occurrence.normalArguments,
                if (occurrence.hasTrailingLambda) occurrence.normalArgumentRanges.dropLast(1)
                else occurrence.normalArgumentRanges,
                occurrence.normalArgumentNames
            )
        }
    }

    private fun addParameterInlayHints(
        destination: MutableList<InlayHint>,
        parameters: List<MCFPPFunctionParameter>,
        arguments: List<String>,
        ranges: List<Range>,
        argumentNames: List<String?> = emptyList()
    ) {
        ranges.forEachIndexed { index, range ->
            if (argumentNames.getOrNull(index) != null) return@forEachIndexed
            val parameter = parameters.getOrNull(index) ?: return@forEachIndexed
            val parameterName = parameter.name?.takeIf { it.isNotBlank() } ?: return@forEachIndexed
            if (arguments.getOrNull(index)?.trim() == parameterName) {
                return@forEachIndexed
            }
            destination += InlayHint(range.start, Either.forLeft("$parameterName:")).apply {
                kind = InlayHintKind.Parameter
                paddingLeft = false
                paddingRight = true
                setTooltip(parameter.typeName)
            }
        }
    }

    private fun buildSignatureInformation(symbol: MCFPPSymbol, context: MCFPPCallContext): SignatureInformation {
        val parameters = symbol.parameters + symbol.contextParameters
        val groupParameters = parameters.filter {
            it.isReadOnly == (context.argumentGroup == MCFPPArgumentGroup.READ_ONLY)
        }
        val groupOffset = if (context.argumentGroup == MCFPPArgumentGroup.NORMAL) {
            parameters.count { it.isReadOnly }
        } else {
            0
        }
        val named = context.arguments.getOrNull(context.activeParameter)?.takeIf { '=' in it }?.substringBefore('=')?.trim()
        val activeParameter = parameters.indexOfFirst { named != null && it.name == named }.takeIf { it >= 0 } ?: groupParameters
            .takeIf { it.isNotEmpty() }
            ?.let { groupOffset + context.activeParameter.coerceAtMost(it.lastIndex) }
        return SignatureInformation(buildSignatureLabel(symbol, context.name)).apply {
            symbol.documentation?.takeIf { it.isNotBlank() }?.let {
                documentation = Either.forRight(MarkupContent(MarkupKind.MARKDOWN, DocumentationMarkdown.render(it)))
            }
            this.parameters = parameters.map { parameter ->
                val description = parameter.name?.let { DocumentationMarkdown.parameter(symbol.documentation, it) }
                if (description == null) ParameterInformation(parameter.label())
                else ParameterInformation(parameter.label(), MarkupContent(MarkupKind.MARKDOWN, description))
            }
            this.activeParameter = activeParameter
        }
    }

}
