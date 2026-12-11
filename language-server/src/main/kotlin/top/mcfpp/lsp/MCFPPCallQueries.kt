package top.mcfpp.lsp

import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.SymbolKind
import top.mcfpp.antlr.mcfppParser
import top.mcfpp.language.McfppCodeMask

internal class MCFPPCallQueries(private val workspace: MCFPPWorkspaceView) {
    fun resolveCallableSymbols(
        analysis: MCFPPDocumentAnalysis,
        context: MCFPPCallContext,
        position: Position
    ): List<MCFPPSymbol> {
        if (context.qualifierSeparator == null) {
            if (context.argumentGroup == MCFPPArgumentGroup.NORMAL)
                MCFPPVectors.constructor(context.name, analysis.targetVersion)?.let { return listOf(it) }
            val value = workspace.resolveLocalSymbol(analysis, context.name, position)
                ?: workspace.resolveGlobalSymbol(analysis, context.name, position)
            if (value != null && value.kind in setOf(SymbolKind.Variable, SymbolKind.Constant, SymbolKind.Field)) {
                return callableValues(analysis, value, emptySet())
            }
        }
        val symbols = when (context.qualifierSeparator) {
            '.' -> {
                val receiver = context.qualifier ?: return emptyList()
                if (context.name == "new" && !workspace.factoryTypeReceiver(analysis, receiver, position)) return emptyList()
                val receiverType = resolveReceiverTypeAt(analysis, receiver, position) ?: return emptyList()
                val members = workspace.accessibleMemberSymbolsForType(analysis, receiverType, position)
                    .filter { it.name == context.name }
                members.filter { it.kind in CALLABLE_SYMBOL_KINDS }.ifEmpty {
                    members.filter { it.kind in setOf(SymbolKind.Field, SymbolKind.Property) }
                        .flatMap { callableValues(analysis, it, emptySet()) }
                }
            }
            ':' -> {
                val namespace = context.qualifier?.let { resolveNamespaceQualifier(analysis, it) } ?: return emptyList()
                workspace.workspaceSymbols().filter { symbol ->
                    symbol.kind in CALLABLE_SYMBOL_KINDS && symbol.name == context.name && symbol.namespaceName == namespace
                }
            }
            else -> {
                val aliasedImport = analysis.imports.firstOrNull { imported -> imported.alias == context.name }
                if (aliasedImport != null) {
                    workspace.workspaceSymbols().filter { symbol ->
                        symbol.kind in CALLABLE_SYMBOL_KINDS &&
                            symbol.name == aliasedImport.importedName &&
                            symbol.namespaceName == aliasedImport.namespace
                    }
                } else {
                    val currentType = analysis.innermostTypeScope(position)?.name
                    workspace.visibleGlobalSymbolsForDocument(analysis).filter { symbol ->
                        symbol.kind in CALLABLE_SYMBOL_KINDS &&
                            symbol.name == context.name &&
                            (symbol.containerName == currentType && currentType != null ||
                                symbol.receiverType == currentType && currentType != null ||
                                (symbol.topLevel || symbol.kind == SymbolKind.Constructor && symbol.containerName == context.name) &&
                                workspace.isAccessibleByOriginalName(analysis, symbol))
                    }
                }
            }
        }
        return symbols
            .filter { workspace.isMemberAccessible(analysis, it, position) }
            .filter { symbol ->
                context.argumentGroup != MCFPPArgumentGroup.READ_ONLY || symbol.parameters.any { it.isReadOnly } ||
                    symbol.typeParameters.isNotEmpty()
            }
            .distinctBy { symbolIdentityKey(it) }
            .map(workspace::withNativeMetadata)
    }

    private fun callableValues(analysis: MCFPPDocumentAnalysis, value: MCFPPSymbol, visited: Set<String>): List<MCFPPSymbol> {
        val key = symbolIdentityKey(value)
        if (key in visited) return emptyList()
        val reference = value.initializer?.takeIf { FUNCTION_REFERENCE.matches(it) }
        val targets = reference?.let {
            val name = it.substringAfterLast(':')
            val local = if (':' !in it) workspace.resolveLocalSymbol(analysis, name, value.range.start) else null
            if (local != null) {
                if (local.kind in CALLABLE_SYMBOL_KINDS) listOf(local) else callableValues(analysis, local, visited + key)
            } else {
                val namespace = it.substringBefore(':', "").takeIf(String::isNotEmpty)
                    ?.let { qualifier -> resolveNamespaceQualifier(analysis, qualifier) }
                val imported = analysis.imports.firstOrNull { entry -> entry.alias == name && ':' !in it }
                workspace.declarationsForDocument(analysis).filter { symbol ->
                    symbol.kind in CALLABLE_SYMBOL_KINDS && symbol.name == (imported?.importedName ?: name) &&
                        when {
                            ':' in it -> namespace != null && symbol.namespaceName == namespace
                            imported != null -> symbol.namespaceName == imported.namespace
                            else -> workspace.isAccessibleByOriginalName(analysis, symbol)
                        }
                }
            }
        }.orEmpty()
        value.functionValue?.let { signature ->
            val declared = targets.singleOrNull { target ->
                target.contextParameters.map { it.typeName } == signature.contextTypes &&
                    target.parameters.filterNot { it.isReadOnly }.size == signature.parameters.size
            }
            val contexts = declared?.contextParameters ?: signature.contextTypes.mapIndexed { index, type ->
                MCFPPFunctionParameter("context${index + 1}", type)
            }
            return listOf(value.copy(parameters = signature.parameters, contextParameters = contexts,
                typeName = signature.returnType, detail = signature.returnType))
        }
        val type = value.typeName
        val signature = MCFPPValueMembers.callbackSignature(type.orEmpty())
            ?: type?.let { workspace.enumDeclaration(analysis, it)?.enumDataType }
                ?.let(MCFPPValueMembers::callbackSignature)
        if (signature != null) {
            val (arguments, result) = signature
            return listOf(value.copy(parameters = arguments.mapIndexed { index, argument ->
                MCFPPFunctionParameter("arg${index + 1}", argument)
            }, typeName = result, detail = result))
        }
        return targets.map { value.copy(parameters = it.parameters, contextParameters = it.contextParameters,
            typeName = it.typeName, detail = it.detail) }
    }

    fun isConstantReceiver(analysis: MCFPPDocumentAnalysis, receiver: String, position: Position): Boolean {
        val values = MCFPPValueFacts(analysis) { name, at ->
            workspace.resolveLocalSymbol(analysis, name, at) ?: workspace.resolveGlobalSymbol(analysis, name, at)
        }
        val field = lastTopLevelMemberSeparator(receiver).takeIf { it > 0 }?.let { separator ->
            val owner = receiver.substring(0, separator).removeSuffix("?")
            val name = receiver.substring(separator + 1).trim().takeIf(IDENTIFIER_REGEX::matches) ?: return@let null
            resolveReceiverTypeAt(analysis, owner, position)?.let { type ->
                workspace.receiverMembers(analysis, owner, type, position).firstOrNull { it.name == name }
            }
        }
        val stage = if (field == null) values.stage(receiver, position) else values.symbolStage(field, position)
        return stage == MCFPPValueFacts.Stage.CONSTANT
    }

    fun resolveReceiverTypeAt(analysis: MCFPPDocumentAnalysis, receiver: String, position: Position): String? {
        val expression = receiver.trim().removeSuffix("!!").removeSuffix("?").removeSurrounding("(", ")").trim()
        MCFPPDocumentIndex.referenceFactoryType(expression)?.let { return it }
        if (expression.startsWith('{') && expression.endsWith('}')) return "nbt"
        stringLiteralType(expression)?.let { return it }
        if (expression.startsWith('@') && lastTopLevelMemberSeparator(expression) < 0) return "entity"
        val identifier = sourceIdentifier(expression)
        if (identifier != null) {
            val local = workspace.resolveLocalSymbol(analysis, identifier, position)
                ?: workspace.resolveGlobalSymbol(analysis, identifier, position)
            local?.let { symbol ->
                val prefix = analysis.line(position.line).take(position.character)
                val start = prefix.lastIndexOf(expression)
                val receiverPosition = if (start >= 0 && prefix.substring(start + expression.length).trimStart()
                        .let { it.startsWith('.') || it.startsWith("?.") }) Position(position.line, start) else position
                workspace.narrowedReadType(analysis, symbol, receiverPosition)?.let { return it }
                workspace.typeChecker(analysis).declarationType(symbol)?.let { return it }
            }
        }
        if (expression == "this") {
            val owner = analysis.innermostTypeScope(position)?.name ?: return null
            return if (isEntityMemberContext(analysis, owner, position)) MCFPPEntityTemplates.referenceType(owner) else owner
        }
        if (expression == "super") {
            val owner = analysis.innermostTypeScope(position)?.name ?: return null
            val parent = workspace.visibleGlobalSymbolsForDocument(analysis).firstOrNull {
                it.name == owner && it.kind in setOf(SymbolKind.Class)
            }?.superTypes?.firstOrNull()?.let(::normalizeTypeName)
            return if (parent != null && isEntityMemberContext(analysis, owner, position))
                MCFPPEntityTemplates.referenceType(parent) else parent
        }
        if (expression.endsWith(')')) {
            inferExpressionCallReturnType(analysis, expression, position)
                ?.let { return workspace.resolveImportedTypeName(analysis, it) }
            if (CALL_EXPRESSION.matches(expression)) {
                inferNestedCallReturnType(analysis, expression, position)
                    ?.let { return workspace.resolveImportedTypeName(analysis, it) }
            }
        }
        val memberSeparator = lastTopLevelMemberSeparator(expression)
        if (memberSeparator > 0) {
            val ownerExpression = expression.substring(0, memberSeparator).removeSuffix("?")
            val memberName = sourceIdentifier(expression.substring(memberSeparator + 1).trim())
            if (memberName != null) {
                val ownerType = resolveReceiverTypeAt(analysis, ownerExpression, position)
                if (ownerType != null) {
                    return workspace.receiverMembers(analysis, ownerExpression, ownerType, position)
                        .firstOrNull { it.name == memberName && it.isValueMemberOn(ownerType) }
                        ?.typeName
                        ?.let { if (receiver.trimEnd().endsWith("!!")) it.removeSuffix("?") else it }
                        ?.let { workspace.resolveImportedTypeName(analysis, it) }
                }
            }
        }
        if (identifier == null) inferArgumentType(analysis, expression, position)?.let { return it }
        return workspace.resolveReceiverType(analysis, expression)
    }

    /** `this` inside `entity func name()` is the template's `EntityRef`, not the template value. */

    private fun isEntityMemberContext(analysis: MCFPPDocumentAnalysis, type: String, position: Position): Boolean =
        analysis.symbols.any { symbol ->
            symbol.isEntityMember && symbol.kind == SymbolKind.Method &&
                normalizeTypeName(symbol.containerName) == normalizeTypeName(type) &&
                containsPosition(symbol.fullRange, position)
        }

    private fun inferExpressionCallReturnType(
        analysis: MCFPPDocumentAnalysis,
        expression: String,
        position: Position
    ): String? {
        val close = expression.indexOfLast { !it.isWhitespace() }
        if (close < 0 || expression[close] != ')') return null
        val mask = McfppCodeMask.scan(expression, close + 1)
        if (!mask.includes(close)) return null
        var depth = 1
        var open = close - 1
        while (open >= mask.start() && depth > 0) {
            if (mask.includes(open)) when (expression[open]) {
                ')' -> depth++
                '(' -> depth--
            }
            open--
        }
        open++
        if (depth != 0) return null
        var nameEnd = open
        var readOnlyArguments = ""
        var genericClose = open - 1
        while (genericClose >= 0 && expression[genericClose].isWhitespace()) genericClose--
        if (genericClose >= 0 && expression[genericClose] == '>') {
            var angleDepth = 1
            var genericOpen = genericClose - 1
            while (genericOpen >= mask.start() && angleDepth > 0) {
                if (mask.includes(genericOpen)) when (expression[genericOpen]) {
                    '>' -> angleDepth++
                    '<' -> angleDepth--
                }
                genericOpen--
            }
            genericOpen++
            if (angleDepth != 0) return null
            readOnlyArguments = expression.substring(genericOpen, genericClose + 1)
            nameEnd = genericOpen
        }
        while (nameEnd > 0 && expression[nameEnd - 1].isWhitespace()) nameEnd--
        val nameStart = expression.sourceIdentifierStart(nameEnd) ?: return null
        val spelling = expression.substring(nameStart, nameEnd)
        val name = sourceIdentifier(spelling) ?: return null
        var separator = nameStart - 1
        while (separator >= 0 && expression[separator].isWhitespace()) separator--
        if (separator < 0 || expression[separator] != '.') return null
        val ownerExpression = expression.substring(0, separator).trim()
        val ownerType = resolveReceiverTypeAt(analysis, ownerExpression, position) ?: return null
        val syntheticCall = spelling + readOnlyArguments + expression.substring(open, close + 1)
        if (name == "filter" && filterElementType(ownerType) != null) {
            val end = MCFPPTextChanges.positionToOffset(analysis.analysisText, position)
            val start = analysis.analysisText.lastIndexOf(expression, end)
            if (start >= 0) workspace.typeChecker(analysis).expressionType(expression, start)?.let { return it }
        }
        if (name == "dat") {
            val host = top.mcfpp.language.EntityBuiltins.simple(ownerType)
            val fallback = if (host == "Storage" || host == "BlockRef") "NBTView<nbt>" else
                workspace.receiverMembers(analysis, ownerExpression, ownerType, position)
                    .firstOrNull { it.name == "dat" && it.typeName != "NBTView<S>" }?.typeName
                    ?: workspace.entityDataView(analysis, ownerType)
            top.mcfpp.language.NbtBuiltins.datCallType(syntheticCall, ownerType, null, fallback)?.let { return it }
        }
        val callPosition = offsetToPosition(syntheticCall, syntheticCall.lastIndexOf(')'))
        val context = MCFPPCallContextFinder.findCandidates(syntheticCall, callPosition).firstOrNull() ?: return null
        val symbol = workspace.accessibleMemberSymbolsForType(analysis, ownerType, position)
            .asSequence()
            .filter { it.kind in CALLABLE_SYMBOL_KINDS && it.name == name }
            .map { instantiate(it, context.copy(argumentPositions = emptyList()), analysis, position) }
            .maxByOrNull { signatureMatchScore(it, context, analysis, position) }
            ?: return null
        val returnType = symbol.typeName ?: symbol.detail ?: return null
        return substituteTypeParameters(returnType, typeParameterSubstitutions(symbol, context.readOnlyArguments))
    }

    fun signatureMatchScore(
        symbol: MCFPPSymbol,
        context: MCFPPCallContext,
        analysis: MCFPPDocumentAnalysis,
        position: Position,
        argumentExpressions: List<mcfppParser.ExpressionContext?> = emptyList()
    ): Int {
        val parameters = symbol.parameters.filter {
            it.isReadOnly == (context.argumentGroup == MCFPPArgumentGroup.READ_ONLY)
        }
        val nonBlankArguments = context.arguments.indexOfLast { it.isNotBlank() }.let { last ->
            if (last < 0) 0 else last + 1
        }
        var score = 0
        score += when {
            parameters.isEmpty() && nonBlankArguments == 0 -> 24
            context.activeParameter < parameters.size -> 30
            else -> -40 * (context.activeParameter - parameters.size + 1)
        }
        val required = parameters.count { !it.hasDefault }
        score += when {
            nonBlankArguments > parameters.size -> -30 * (nonBlankArguments - parameters.size)
            nonBlankArguments >= required -> 12
            else -> -4 * (required - nonBlankArguments)
        }
        context.arguments.forEachIndexed { index, argument ->
            val parameter = parameters.getOrNull(index) ?: return@forEachIndexed
            val argumentType = inferArgumentType(analysis, argument, context.argumentPositions.getOrNull(index) ?: position, argumentExpressions.getOrNull(index))
            val parameterType = substituteTypeParameters(
                parameter.typeName,
                typeParameterSubstitutions(symbol, context.readOnlyArguments)
            )
            if (argument.trimStart().startsWith('{') && workspace.templateSchema(analysis).fields(parameterType) != null) {
                score += 20
                return@forEachIndexed
            }
            val source = argumentExpressions.getOrNull(index)?.text ?: argument
            score += typeCompatibilityScore(argumentType, parameterType, analysis, source)
        }
        return score
    }

    private val argumentTypeInferences = ThreadLocal.withInitial { mutableSetOf<String>() }

    fun inferArgumentType(
        analysis: MCFPPDocumentAnalysis,
        rawArgument: String,
        position: Position,
        expression: mcfppParser.ExpressionContext? = null
    ): String? {
        val key = "${analysis.uri}|${position.line}:${position.character}|$rawArgument"
        val pending = argumentTypeInferences.get()
        if (!pending.add(key)) return null
        return try {
            inferArgumentTypeUnchecked(analysis, rawArgument, position, expression)
        } finally {
            pending.remove(key)
            if (pending.isEmpty()) argumentTypeInferences.remove()
        }
    }

    private fun inferArgumentTypeUnchecked(
        analysis: MCFPPDocumentAnalysis,
        rawArgument: String,
        position: Position,
        expression: mcfppParser.ExpressionContext?
    ): String? {
        val argument = rawArgument.trim()
        if (argument.isEmpty()) return null
        MCFPPDocumentIndex.referenceFactoryType(argument)?.let { return it }
        MCFPPLiteralTypes.valueScalar(argument)?.let { return it.canonical }
        workspace.enumMemberDeclaration(analysis, argument)?.typeName?.let { return it }
        stringLiteralType(argument)?.let { return it }
        if (argument.startsWith('@') && lastTopLevelMemberSeparator(argument) < 0) return "entity"
        if (expression == null && CALL_EXPRESSION.matches(argument)) {
            inferNestedCallReturnType(analysis, argument, position)?.let { return it }
        }
        sourceIdentifier(argument)?.let { name ->
            val symbol = workspace.resolveLocalSymbol(analysis, name, position)
                ?: workspace.resolveGlobalSymbol(analysis, name, position)
            if (symbol != null) {
                workspace.narrowedReadType(analysis, symbol, position)?.let { return it }
                val owner = if (symbol.uri == analysis.uri) analysis else workspace.allAnalyses()[symbol.uri] ?: analysis
                workspace.typeChecker(owner).declarationType(symbol)?.let { return it }
            }
        }
        val checker = workspace.typeChecker(analysis)
        return if (expression != null) checker.expressionType(expression)
        else checker.expressionType(argument, MCFPPTextChanges.positionToOffset(analysis.analysisText, position))
    }

    private fun inferNestedCallReturnType(
        analysis: MCFPPDocumentAnalysis,
        callText: String,
        position: Position
    ): String? {
        val closingOffset = callText.lastIndexOf(')').takeIf { it >= 0 } ?: callText.length
        val callPosition = offsetToPosition(callText, closingOffset)
        val context = MCFPPCallContextFinder.findCandidates(callText, callPosition).firstOrNull() ?: return null
        val symbol = resolveCallableSymbols(analysis, context, position)
            .map { instantiate(it, context.copy(argumentPositions = emptyList()), analysis, position) }
            .maxByOrNull { signatureMatchScore(it, context, analysis, position) }
            ?: return null
        val returnType = symbol.typeName ?: symbol.detail ?: return null
        return substituteTypeParameters(returnType, typeParameterSubstitutions(symbol, context.readOnlyArguments))
    }

    private fun typeCompatibilityScore(
        argumentType: String?,
        parameterType: String,
        analysis: MCFPPDocumentAnalysis,
        argumentSource: String,
    ): Int {
        val checker by lazy { workspace.typeChecker(analysis) }
        val actualType = MCFPPLiteralTypes.contextualDecimal(
            argumentSource, parameterType, { workspace.expandTypeAlias(analysis, it) },
        ) { expected, actual -> checker.isAssignable(expected, actual) }
            ?: argumentType?.let { workspace.expandTypeAlias(analysis, it) }
            ?: return 0
        val expectedType = workspace.expandTypeAlias(analysis, parameterType)
        val literalParameter = MCFPPLiteralTypes.values(expectedType)
        val literalArgument = MCFPPLiteralTypes.values(actualType)
        if (literalParameter.isNotEmpty() || literalArgument.isNotEmpty()) {
            if (!checker.isAssignable(expectedType, actualType)) return -8
            return when {
                expectedType == "any" -> 4
                literalParameter.isEmpty() -> {
                    val base = MCFPPLiteralTypes.memberOwner(actualType)
                    if (normalizeTypeName(base) == normalizeTypeName(expectedType)) 16 else 7
                }
                MCFPPLiteralTypes.union(expectedType).isEmpty() -> 32
                else -> 30 - literalParameter.size.coerceAtMost(12)
            }
        }
        val argument = normalizeTypeName(actualType)?.lowercase() ?: return 0
        val parameter = normalizeTypeName(expectedType)?.lowercase() ?: return 0
        return when {
            argument == parameter -> 16
            parameter == "any" -> 4
            argument in NUMERIC_TYPES && parameter in NUMERIC_TYPES ->
                if (checker.isAssignable(expectedType, actualType)) 7 else -8
            else -> workspace.inheritanceDistance(analysis, argument, parameter)
                ?.let { distance -> 14 - distance.coerceAtMost(8) }
                ?: -8
        }
    }

    fun resolveCallTarget(
        analysis: MCFPPDocumentAnalysis,
        occurrence: MCFPPReferenceOccurrence
    ): MCFPPSymbol? {
        val receiver = if (occurrence.namespaceQualifier == null) {
            analysis.receiverBefore(occurrence.range.end)
        } else {
            null
        }
        val normalContext = MCFPPCallContext(
            name = occurrence.name,
            qualifier = occurrence.namespaceQualifier ?: receiver,
            qualifierSeparator = when {
                occurrence.namespaceQualifier != null -> ':'
                receiver != null -> '.'
                else -> null
            },
            argumentGroup = MCFPPArgumentGroup.NORMAL,
            activeParameter = (occurrence.normalArguments.size - 1).coerceAtLeast(0),
            arguments = occurrence.normalArguments,
            readOnlyArguments = occurrence.readOnlyArguments,
            argumentPositions = occurrence.normalArgumentRanges.map { it.start }
        )
        val candidates = resolveCallableSymbols(analysis, normalContext, occurrence.range.start)
        if (candidates.isEmpty()) return null
        val normalExpressions = normalContext.parsedArguments(analysis)
        val readOnlyContext = normalContext.copy(
            argumentGroup = MCFPPArgumentGroup.READ_ONLY,
            activeParameter = occurrence.readOnlyArguments.lastIndex,
            arguments = occurrence.readOnlyArguments,
            argumentPositions = occurrence.readOnlyArgumentRanges.map { it.start }
        ).takeIf { it.arguments.isNotEmpty() }
        val readOnlyExpressions = readOnlyContext?.parsedArguments(analysis).orEmpty()
        return candidates.map { instantiate(it, normalContext, analysis, occurrence.range.start, normalExpressions) }.maxByOrNull { candidate ->
            var score = signatureMatchScore(candidate, normalContext, analysis, occurrence.range.start, normalExpressions)
            if (readOnlyContext != null) {
                score += signatureMatchScore(
                    candidate,
                    readOnlyContext,
                    analysis,
                    occurrence.range.start,
                    readOnlyExpressions
                )
            }
            score
        }
    }

    fun instantiate(
        symbol: MCFPPSymbol,
        context: MCFPPCallContext,
        analysis: MCFPPDocumentAnalysis,
        position: Position,
        expressions: List<mcfppParser.ExpressionContext?> = emptyList(),
    ): MCFPPSymbol {
        val explicit = typeParameterSubstitutions(symbol, context.readOnlyArguments)
        val member = MCFPPValueMembers.substitute(symbol.copy(typeParameters = (symbol.typeParameters +
            symbol.parameters.filter { it.isReadOnly && it.typeName.equals("type", true) }.mapNotNull { it.name }).distinct()), explicit)
        if (context.argumentGroup != MCFPPArgumentGroup.NORMAL) return member
        val checker by lazy { workspace.typeChecker(analysis) }
        return MCFPPValueMembers.instantiate(member, context.arguments.size, checker::genericFieldType) { index, expected ->
            val raw = context.arguments[index]
            val expression = expressions.getOrNull(index)
            val start = context.argumentPositions.getOrNull(index) ?: position
            val callback = MCFPPValueMembers.callbackSignature(expected)
            if (callback != null && raw.trimStart().startsWith('{')) {
                checker.callbackType(expression ?: analysis.argumentAt(start, raw), raw, callback.first)
            } else inferArgumentType(analysis, raw, start, expression)
        }
    }

    private companion object {
        val FUNCTION_REFERENCE = Regex("(?:[A-Za-z_][A-Za-z0-9_.]*:)?[A-Za-z_][A-Za-z0-9_]*")
        val CALL_EXPRESSION = Regex("([A-Za-z_][A-Za-z0-9_.:]*)\\s*(?:<.*>)?\\s*\\(.*\\)")
        val NUMERIC_TYPES = setOf("byte", "short", "int", "long", "float", "double")
    }
}
