package top.mcfpp.lsp

import top.mcfpp.syntax.IdentifierSyntax
import org.antlr.v4.runtime.BaseErrorListener
import org.antlr.v4.runtime.CharStreams
import org.antlr.v4.runtime.CommonTokenStream
import org.antlr.v4.runtime.ParserRuleContext
import org.antlr.v4.runtime.tree.ParseTree
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.SymbolKind
import top.mcfpp.antlr.mcfppLexer
import top.mcfpp.antlr.mcfppParser
import top.mcfpp.antlr.mcfppParserBaseVisitor
import top.mcfpp.language.ContextBuiltins
import top.mcfpp.language.StructuralTypes

class MCFPPTypeChecker(
    private val document: MCFPPDocumentAnalysis,
    private val visibleGlobals: List<MCFPPSymbol>,
    private val resolveLocalSymbol: (String, Position) -> MCFPPSymbol?,
    private val resolveGlobalSymbol: (String, Position) -> MCFPPSymbol?,
    private val resolveCallSymbol: (MCFPPReferenceOccurrence) -> MCFPPSymbol?,
    private val resolveMemberSymbol: (String, String, Position) -> MCFPPSymbol?,
    private val resolveImportedType: (String) -> String = { it },
    private val contextualLiteralType: (Int, Int) -> String? = { _, _ -> null },
    private val resolveEnumDeclaration: (String) -> MCFPPSymbol? = { name ->
        visibleGlobals.firstOrNull { it.kind == SymbolKind.Enum && it.name == name }
    },
    private val resolveEnumMember: (String) -> MCFPPSymbol? = { name ->
        visibleGlobals.firstOrNull { it.kind == SymbolKind.EnumMember && it.typeName == name }
    },
    private val narrowing: MCFPPNarrowing =
        MCFPPNarrowing(document, visibleGlobals, resolveLocalSymbol, resolveGlobalSymbol, resolveImportedType),
) {
    private val inferredSymbolTypes = linkedMapOf<String, String>()
    private val expressionTypeCache = HashMap<Pair<Int, String>, String?>()
    private val assignmentChecks = mutableSetOf<Pair<String?, String?>>()
    private val inferringSymbols = mutableSetOf<String>()
    private val lambdaBindings = ArrayDeque<Map<String, String>>()

    internal fun declarationType(symbol: MCFPPSymbol): String? {
        if (symbol.uri == document.uri && (symbol.typeName == null || symbol.hasProvisionalCallbackType)) {
            document.callbackParameterType(symbol, { receiver, offset -> expressionType(receiver, offset) }, resolveMemberSymbol)?.let { return it }
        }
        if (!symbol.isReadOnly || symbol.initializer == null) symbol.typeName?.let { return it }
        symbol.functionValue?.typeName()?.let { return it }
        if (symbol.uri != document.uri) return symbol.typeName
        val initializer = symbol.initializer ?: return null
        val position = symbol.initializerStart ?: symbol.selectionRange.start
        val key = symbolIdentityKey(symbol)
        if (!inferringSymbols.add(key)) return null
        return try {
            val type = expressionType(initializer, MCFPPTextChanges.positionToOffset(document.analysisText, position), symbol.typeName)
            type?.takeIf { symbol.typeName == null || isAssignable(symbol.typeName, it) }
                ?.let { inferredDeclarationType(symbol, it) } ?: symbol.typeName
        } finally {
            inferringSymbols.remove(key)
        }
    }

    // A field's ? describes whether its storage is present. An ordinary variable
    // carries the value type even when evaluating its initializer is an error.
    private fun inferredDeclarationType(symbol: MCFPPSymbol, type: String?): String? {
        if (type == null || symbol.isReadOnly) return type
        val widened = if (MCFPPLiteralTypes.scalar(type) != null || resolveEnumMember(type) != null) MCFPPLiteralTypes.widen(type) else type
        return if (symbol.kind == SymbolKind.Variable) widened.removeSuffix("?") else widened
    }

    internal fun narrowedType(symbol: MCFPPSymbol, position: Position): String? = narrowing.typeAt(symbol, position)

    private inline fun <reified T : ParserRuleContext> unwrapExpression(start: ParseTree?): T? {
        var node = start
        while (node != null) {
            if (node is T) return node
            node = if (node is mcfppParser.BucketExpressionContext) node.expression()
                else if (node.childCount == 1) node.getChild(0) else null
        }
        return null
    }

    private data class FieldAccess(val receiver: MCFPPSymbol, val name: String)

    private data class RecordPresence(val complete: Boolean = false, val fields: Map<String, Boolean?> = emptyMap()) {
        fun present(name: String): Boolean? = if (name in fields) fields[name] else if (complete) false else null

        fun join(other: RecordPresence): RecordPresence {
            val keys = fields.keys + other.fields.keys
            return RecordPresence(complete && other.complete, keys.associateWith { name ->
                present(name).takeIf { it == other.present(name) }
            })
        }
    }

    fun collectDiagnostics(): List<Diagnostic> {
        val tree = document.compilationUnit ?: run {
            val lexer = mcfppLexer(CharStreams.fromString(document.analysisText))
            lexer.removeErrorListeners()
            lexer.addErrorListener(BaseErrorListener())
            val parser = mcfppParser(CommonTokenStream(lexer))
            parser.removeErrorListeners()
            parser.addErrorListener(BaseErrorListener())
            parser.compilationUnit()
        }
        val diagnostics = mutableListOf<Diagnostic>()
        val collector = DiagnosticCollector(diagnostics)
        collector.visitCompilationUnit(tree)
        diagnostics += narrowing.predicateDiagnostics() + indexedCallDiagnostics(document, resolveCallSymbol, ::isAssignable, { inferExpressionType(it, null) }, ::callbackType)
        return diagnostics.distinctBy { listOf(it.range.start.line, it.range.start.character, it.message).joinToString("|") }
    }

    private inner class DiagnosticCollector(
        private val diagnostics: MutableList<Diagnostic>
    ) : mcfppParserBaseVisitor<Unit>() {
        private val functionReturnTypes = ArrayDeque<String>()
        private val providedContexts = ArrayDeque<Pair<Position, List<Pair<String, String?>>>>()
        private var presence = emptyMap<MCFPPSymbol, RecordPresence>()

        private fun localReceiver(expression: mcfppParser.VarWithSelectorContext): MCFPPSymbol? {
            val primary = expression.jvmAccessExpression()?.propertyOperator() ?: return null
            if (primary.propertyOperatorExpression().isNotEmpty()) return null
            val variable = primary.primary()?.`var`()?.varWithSuffix() ?: return null
            if (variable.identifierSuffix().isNotEmpty()) return null
            val name = variable.Identifier()?.text?.let(IdentifierSyntax::canonicalName) ?: return null
            return resolveLocalSymbol(name, tokenPosition(variable.start))?.takeUnless { it.topLevel }
        }

        private fun fieldAccess(expression: mcfppParser.VarWithSelectorContext?): FieldAccess? {
            val selector = expression?.selector()?.singleOrNull()?.takeIf { it.DOT() != null } ?: return null
            val member = selector.`var`()?.varWithSuffix()?.takeIf { it.identifierSuffix().isEmpty() } ?: return null
            val receiver = localReceiver(expression) ?: return null
            return FieldAccess(receiver, member.Identifier()?.text?.let(IdentifierSyntax::canonicalName) ?: return null)
        }

        private fun recordPresence(expression: mcfppParser.ExpressionContext?): RecordPresence? {
            if (expression?.text?.filterNot(Char::isWhitespace) == "{}") return RecordPresence(complete = true)
            val record = unwrapExpression<mcfppParser.NbtCompoundContext>(expression) ?: return null
            return RecordPresence(complete = true, record.nbtKeyValuePair().associate {
                it.key.text.removeSurrounding("\"").removeSurrounding("'") to
                    (unwrapExpression<mcfppParser.ValueContext>(it.expression())?.NULL() == null)
            })
        }

        private fun assume(field: FieldAccess, value: Boolean?) {
            val record = presence[field.receiver] ?: RecordPresence()
            presence = presence + (field.receiver to record.copy(fields = record.fields + (field.name to value)))
        }

        private fun guard(condition: ParserRuleContext?): Pair<FieldAccess, Boolean>? {
            val equality = unwrapExpression<mcfppParser.EqualityExpressionContext>(condition) ?: return null
            val present = when (equality.op.singleOrNull()?.type) {
                mcfppParser.EXCL_EQ -> true
                mcfppParser.EQEQ -> false
                else -> return null
            }
            val (left, right) = equality.relationalExpression()
            val expression = when {
                unwrapExpression<mcfppParser.ValueContext>(right)?.NULL() != null -> left
                unwrapExpression<mcfppParser.ValueContext>(left)?.NULL() != null -> right
                else -> return null
            }
            return fieldAccess(unwrapExpression<mcfppParser.VarWithSelectorContext>(expression))?.let { it to present }
        }

        override fun visitStatement(ctx: mcfppParser.StatementContext) {
            // Contexts, loops, raw commands and callbacks can run with different incoming storage.
            val barrier = ctx.fieldDeclaration() == null && ctx.statementExpression() == null &&
                ctx.ifStatement() == null && ctx.returnStatement() == null
            if (barrier) presence = emptyMap()
            super.visitStatement(ctx)
            if (barrier) presence = emptyMap()
        }

        override fun visitContextScopeStatement(ctx: mcfppParser.ContextScopeStatementContext) {
            providedContexts.addLast(tokenPosition(ctx.block().start) to ctx.normalArgs().argumentExpressions().map {
                val identifier = sourceIdentifier(it.text)
                val position = tokenPosition(it.start)
                val symbol = identifier?.let { name -> resolveLocalSymbol(name, position) }
                (symbol?.let(::symbolIdentityKey) ?: it.text) to inferExpressionType(it)
            })
            try { super.visitContextScopeStatement(ctx) } finally { providedContexts.removeLast() }
        }

        override fun visitVarWithSelector(ctx: mcfppParser.VarWithSelectorContext) {
            var owner = inferJvmAccessType(ctx.jvmAccessExpression())
            for (selector in ctx.selector()) {
                val name = selector.memberKeyword()?.text ?: selector.`var`()?.varWithSuffix()?.Identifier()?.text?.let(IdentifierSyntax::canonicalName)
                    ?: selector.`var`()?.functionCall()?.namespaceID()?.text
                if (owner != null && ContextBuiltins.isType(owner) && name != null && top.mcfpp.language.EntityBuiltins.member(owner, name) == null)
                    diagnostics += Diagnostic(contextRange(selector), "Context `$owner` has no member `$name`", DiagnosticSeverity.Error, "mcfpp")
                owner = name?.let { top.mcfpp.language.EntityBuiltins.member(owner, it)?.type() }
                    ?: inferMemberVarType(owner, selector.`var`())
            }
            super.visitVarWithSelector(ctx)
        }

        override fun visitFunctionDeclaration(ctx: mcfppParser.FunctionDeclarationContext) {
            val declaration = ctx.functionDeclarationPart()
            withFunctionReturnContract(
                functionName = declaration?.Identifier()?.text?.let(IdentifierSyntax::canonicalName),
                typeName = declaredFunctionResult(declaration),
                body = ctx.curlBlock(),
                diagnosticRange = declaration?.Identifier()?.symbol?.let(::tokenRange) ?: contextRange(ctx)
            ) {
                super.visitFunctionDeclaration(ctx)
            }
        }

        override fun visitInlineFunctionDeclaration(ctx: mcfppParser.InlineFunctionDeclarationContext) {
            val declaration = ctx.functionDeclarationPart()
            withFunctionReturnContract(
                functionName = declaration?.Identifier()?.text?.let(IdentifierSyntax::canonicalName),
                typeName = declaredFunctionResult(declaration),
                body = ctx.curlBlock(),
                diagnosticRange = declaration?.Identifier()?.symbol?.let(::tokenRange) ?: contextRange(ctx)
            ) {
                super.visitInlineFunctionDeclaration(ctx)
            }
        }

        override fun visitCompileTimeFuncDeclaration(ctx: mcfppParser.CompileTimeFuncDeclarationContext) {
            val declaration = ctx.functionDeclarationPart()
            withFunctionReturnContract(
                functionName = declaration?.Identifier()?.text?.let(IdentifierSyntax::canonicalName),
                typeName = declaredFunctionResult(declaration),
                body = ctx.curlBlock(),
                diagnosticRange = declaration?.Identifier()?.symbol?.let(::tokenRange) ?: contextRange(ctx)
            ) {
                super.visitCompileTimeFuncDeclaration(ctx)
            }
        }

        override fun visitTemplateFunctionDeclaration(ctx: mcfppParser.TemplateFunctionDeclarationContext) {
            val declaration = ctx.functionDeclarationPart()
            withFunctionReturnContract(
                functionName = declaration?.Identifier()?.text?.let(IdentifierSyntax::canonicalName),
                typeName = declaredFunctionResult(declaration),
                body = ctx.curlBlock(),
                diagnosticRange = declaration?.Identifier()?.symbol?.let(::tokenRange) ?: contextRange(ctx)
            ) {
                super.visitTemplateFunctionDeclaration(ctx)
            }
        }

        override fun visitExtensionFunctionDeclaration(ctx: mcfppParser.ExtensionFunctionDeclarationContext) {
            val identifier = ctx.getTokens(mcfppParser.Identifier).lastOrNull()
            withFunctionReturnContract(
                functionName = identifier?.text,
                typeName = if (ctx.typePredicate() != null) "bool" else ctx.functionReturnType()?.text,
                body = ctx.curlBlock(),
                diagnosticRange = identifier?.symbol?.let(::tokenRange) ?: contextRange(ctx)
            ) {
                super.visitExtensionFunctionDeclaration(ctx)
            }
        }

        override fun visitOperationOverrideDeclaration(ctx: mcfppParser.OperationOverrideDeclarationContext) {
            val operator = ctx.supportOperator()
            withFunctionReturnContract(
                functionName = "operator ${operator?.text.orEmpty()}",
                typeName = ctx.functionReturnType()?.text,
                body = ctx.curlBlock(),
                diagnosticRange = operator?.let(::contextRange) ?: contextRange(ctx)
            ) {
                super.visitOperationOverrideDeclaration(ctx)
            }
        }

        override fun visitNativeOperationOverrideDeclaration(ctx: mcfppParser.NativeOperationOverrideDeclarationContext) {
            val operator = ctx.supportOperator()
            withFunctionReturnContract(
                functionName = "operator ${operator?.text.orEmpty()}",
                typeName = ctx.functionReturnType()?.text,
                body = null,
                diagnosticRange = operator?.let(::contextRange) ?: contextRange(ctx)
            ) {
                super.visitNativeOperationOverrideDeclaration(ctx)
            }
        }

        override fun visitTemplateConstructorDeclaration(ctx: mcfppParser.TemplateConstructorDeclarationContext) {
            val owner = generateSequence(ctx.parent) { it.parent }.filterIsInstance<mcfppParser.TemplateDeclarationContext>().firstOrNull()
            if (owner?.ENTITY() == null)
                diagnostics += Diagnostic(tokenRange(ctx.start), "`constructor` has been removed. Use `new(...) { return { ... } }` to return a complete object.", DiagnosticSeverity.Error, "mcfpp")
            withFunctionReturnType("void") {
                super.visitTemplateConstructorDeclaration(ctx)
            }
        }

        override fun visitTemplateFactoryDeclaration(ctx: mcfppParser.TemplateFactoryDeclarationContext) {
            val owner = document.innermostTypeScope(tokenPosition(ctx.start))?.name ?: "any"
            withFunctionReturnContract("new", owner, ctx.curlBlock(), tokenRange(ctx.start)) {
                super.visitTemplateFactoryDeclaration(ctx)
            }
        }

        override fun visitPrimary(ctx: mcfppParser.PrimaryContext) {
            if (ctx.THIS() != null && generateSequence(ctx.parent) { it.parent }
                    .takeWhile { it !is mcfppParser.TemplateFunctionDeclarationContext }
                    .any { it is mcfppParser.TemplateFactoryDeclarationContext }) {
                diagnostics += Diagnostic(contextRange(ctx), "A `new` factory has no `this` receiver. Return a complete object explicitly.", DiagnosticSeverity.Error, "mcfpp")
            }
            super.visitPrimary(ctx)
        }

        override fun visitElvisExpression(ctx: mcfppParser.ElvisExpressionContext) {
            val expected = inferAdditiveType(ctx.additiveExpression())?.removeSuffix("?")
            ctx.elvisOperand().forEach { operand ->
                val actual = operand.additiveExpression()?.let(::inferAdditiveType)
                if (!isAssignable(expected, actual)) diagnostics += typeMismatchDiagnostic(contextRange(operand), expected, actual, "Elvis fallback")
            }
            super.visitElvisExpression(ctx)
        }

        override fun visitFieldDeclaration(ctx: mcfppParser.FieldDeclarationContext) {
            val expectedType = ctx.type()?.text?.trim()?.let { if (ctx.QUEST() == null) it else "$it?" }
            val initializer = ctx.expression()
            val variableName = ctx.Identifier()?.text?.let(IdentifierSyntax::canonicalName)
            val declarationPosition = ctx.Identifier()?.symbol?.let(::tokenPosition)
            val declarationSymbol = if (variableName != null && declarationPosition != null) {
                resolveLocalSymbol(variableName, declarationPosition) ?: resolveGlobalSymbol(variableName, declarationPosition)
            } else {
                null
            }
            if (initializer != null) {
                var actualType = inferExpressionType(initializer, expectedType)
                val field = fieldAccess(unwrapExpression<mcfppParser.VarWithSelectorContext>(initializer))
                val exists = field?.let { presence[it.receiver]?.present(it.name) }
                val absent = actualType?.endsWith('?') == true && exists == false
                if (actualType?.endsWith('?') == true && exists == true) actualType = actualType.removeSuffix("?")
                if (absent) {
                    diagnostics += Diagnostic(contextRange(initializer),
                        "Optional field '${field.name}' may be absent. Use ?: or check it for null before reading.",
                        DiagnosticSeverity.Error, "mcfpp")
                } else if (expectedType != null && !isAssignable(expectedType, actualType)) {
                    diagnostics += typeMismatchDiagnostic(
                        ctx.Identifier()?.symbol?.let(::tokenRange) ?: contextRange(ctx),
                        expectedType,
                        actualType,
                        ctx.Identifier()?.text?.let(IdentifierSyntax::canonicalName) ?: "value"
                    )
                }
                if (expectedType == null && declarationSymbol != null) {
                    (declarationSymbol.functionValue?.typeName() ?: inferredDeclarationType(declarationSymbol, actualType))?.let {
                        inferredSymbolTypes[symbolIdentityKey(declarationSymbol)] = it
                    }
                }
            }
            super.visitFieldDeclaration(ctx)
            if (declarationSymbol != null && !declarationSymbol.topLevel) {
                recordPresence(initializer)?.let { presence = presence + (declarationSymbol to it) }
            }
        }

        override fun visitTypeBody(ctx: mcfppParser.TypeBodyContext) {
            ctx.VecType()?.text?.let { MCFPPVectors.typeError(it, document.targetVersion) }?.let {
                diagnostics += Diagnostic(contextRange(ctx), it, DiagnosticSeverity.Error, "mcfpp")
            }
            val spelling = ctx.className()?.takeIf { it.nestedClassName().size == 1 }?.text
            val member = spelling?.let(MCFPPLiteralTypes::enumMember)
            if (member != null && resolveEnumDeclaration(member.first) != null && resolveEnumMember(spelling) == null) {
                diagnostics += Diagnostic(contextRange(ctx), "Unknown enum member type '$spelling'", DiagnosticSeverity.Error, "mcfpp")
            }
            super.visitTypeBody(ctx)
        }

        override fun visitStatementExpression(ctx: mcfppParser.StatementExpressionContext) {
            val target = ctx.varWithSelector()
            val value = ctx.expression()
            if (target != null && value != null && ctx.assignmentOperator() != null) {
                val expectedType = displayAssignmentType(target) ?: inferVarWithSelectorType(target)?.assignmentValueType(target) { inferVarWithSelectorType(target, target.selector().lastOrNull()) }
                val actualType = inferExpressionType(value, expectedType)
                val scoreUpdate = expectedType == "ScoreRef" && ctx.assignmentOperator().ASSIGNMENT() == null
                if (!isAssignable(expectedType, actualType) && !(scoreUpdate && actualType?.let(::normalizeBaseType) == "int")) {
                    diagnostics += typeMismatchDiagnostic(
                        contextRange(target),
                        expectedType,
                        actualType,
                        target.text
                    )
                }
            }
            super.visitStatementExpression(ctx)
            if (target != null && value != null && ctx.assignmentOperator()?.ASSIGNMENT() != null) {
                val field = fieldAccess(target)
                if (field != null) {
                    val type = inferExpressionType(value)
                    assume(field, when {
                        type == "null" -> false
                        type != null && !type.endsWith('?') -> true
                        else -> null
                    })
                } else {
                    val receiver = localReceiver(target)
                    if (receiver != null) {
                        val record = recordPresence(value).takeIf { target.selector().isEmpty() }
                        presence = if (record == null) presence - receiver else presence + (receiver to record)
                    }
                }
            }
        }

        override fun visitInlineLambda(ctx: mcfppParser.InlineLambdaContext) {
            val before = presence
            presence = emptyMap()
            val call = ctx.parent as? mcfppParser.LambdaCallExpressionContext
            val function = call?.functionCall()
            val target = function?.let(::functionCallOccurrence)?.let(resolveCallSymbol)
                ?: call?.varWithSuffix()?.Identifier()?.text?.let(IdentifierSyntax::canonicalName)?.let { resolveGlobalSymbol(it, tokenPosition(ctx.start)) }
            val count = function?.arguments()?.normalArgs().argumentExpressions().size
            val callbackType = target?.parameters?.filterNot { it.isReadOnly }?.getOrNull(count)?.typeName
            val contextResult = ContextBuiltins.callbackBefore(document.analysisText, ctx.start.startIndex)?.resultType()
            val resultType = ctx.declaredLambdaResult() ?: contextResult ?: callbackType?.let(::functionResult)
            try {
                withFunctionReturnType(resultType ?: "?") {
                    if (contextResult == "bool") checkCondition(top.mcfpp.syntax.LambdaBodySyntax.tail(ctx.lambdaBody()))
                    super.visitInlineLambda(ctx)
                }
            } finally {
                presence = before
            }
        }

        override fun visitLambdaCallExpression(ctx: mcfppParser.LambdaCallExpressionContext) {
            super.visitLambdaCallExpression(ctx)
            presence = emptyMap()
        }

        override fun visitReturnStatement(ctx: mcfppParser.ReturnStatementContext) {
            val expectedType = functionReturnTypes.lastOrNull()?.takeUnless { it == "?" }
            val expression = ctx.expression()
            if (expression != null && ContextBuiltins.isType(inferExpressionType(expression)))
                diagnostics += Diagnostic(contextRange(expression), "Scoped context values cannot escape through a return", DiagnosticSeverity.Error, "mcfpp")
            if (expectedType != null) {
                val diagnostic = when {
                    expectedType == "void" && expression != null -> Diagnostic(
                        contextRange(expression),
                        "Void function cannot return a value",
                        DiagnosticSeverity.Error,
                        "mcfpp"
                    )
                    expectedType != "void" && expression == null -> Diagnostic(
                        contextRange(ctx),
                        "Return value required: expected `$expectedType`",
                        DiagnosticSeverity.Error,
                        "mcfpp"
                    )
                    expression != null -> {
                        val actualType = inferExpressionType(expression, expectedType)
                        val unbound = resolveLocalSymbol(expectedType, tokenPosition(ctx.start))?.kind == SymbolKind.TypeParameter
                        if (!unbound && !isAssignable(expectedType, actualType)) {
                            Diagnostic(
                                contextRange(expression),
                                "Return type mismatch: expected `$expectedType`, found `${MCFPPLiteralTypes.diagnosticType(expectedType, actualType)}`",
                                DiagnosticSeverity.Error,
                                "mcfpp"
                            )
                        } else {
                            null
                        }
                    }
                    else -> null
                }
                diagnostic?.let(diagnostics::add)
            }
            super.visitReturnStatement(ctx)
        }

        override fun visitFunctionCall(ctx: mcfppParser.FunctionCallContext) {
            val vector = MCFPPVectors.callDiagnostics(ctx, document.targetVersion, ::contextRange) { inferExpressionType(it) }
            if (vector != null) diagnostics += vector
            else functionCallOccurrence(ctx)?.let(resolveCallSymbol)?.takeUnless { it.validateInlineCallbacks }?.let { validateFunctionCall(ctx, it) }
            super.visitFunctionCall(ctx)
            presence = emptyMap()
        }

        override fun visitIfStatement(ctx: mcfppParser.IfStatementContext) {
            val block = ctx.block() ?: return super.visitIfStatement(ctx)
            val branches = mutableListOf<Map<MCFPPSymbol, RecordPresence>>()
            fun visitBranch(condition: mcfppParser.ConditionExpressionContext?, body: mcfppParser.BlockContext?) {
                checkCondition(condition)
                condition?.let(::visit)
                val before = presence
                val tested = guard(condition)
                tested?.let { (field, value) -> assume(field, value) }
                body?.let(::visit)
                branches.add(presence)
                presence = before
                tested?.let { (field, value) -> assume(field, !value) }
            }
            visitBranch(ctx.conditionExpression(), block)
            ctx.elseIfStatement().forEach { visitBranch(it.conditionExpression(), it.block()) }
            ctx.elseStatement()?.let(::visit)
            branches.add(presence)
            presence = branches.reduce { first, second ->
                first.filterKeys { it in second }.mapValues { (receiver, record) -> record.join(second.getValue(receiver)) }
            }
        }

        override fun visitWhileStatement(ctx: mcfppParser.WhileStatementContext) {
            checkCondition(ctx.conditionExpression())
            super.visitWhileStatement(ctx)
        }

        override fun visitDoWhileStatement(ctx: mcfppParser.DoWhileStatementContext) {
            checkCondition(ctx.expression())
            super.visitDoWhileStatement(ctx)
        }

        private fun checkCondition(expression: mcfppParser.ExpressionContext?) {
            if (expression == null) return
            checkConditionType(inferExpressionType(expression), contextRange(expression))
        }

        private fun checkCondition(condition: mcfppParser.ConditionExpressionContext?) {
            if (condition == null) return
            val actualType = inferCommonBinaryOperatorType(condition.commonBinaryOperatorExpression())
            checkConditionType(actualType, contextRange(condition))
        }

        private fun checkConditionType(actualType: String?, range: Range) {
            if (!isAssignable("bool", actualType)) {
                diagnostics += Diagnostic(
                    range,
                    "Condition must be `bool`, found `${MCFPPLiteralTypes.diagnosticType("bool", actualType)}`",
                    DiagnosticSeverity.Error,
                    "mcfpp"
                )
            }
        }

        private fun withFunctionReturnContract(
            functionName: String?,
            typeName: String?,
            body: mcfppParser.CurlBlockContext?,
            diagnosticRange: Range,
            visitBody: () -> Unit
        ) {
            val returnType = typeName?.trim()?.takeIf { it.isNotEmpty() } ?: "void"
            withFunctionReturnType(returnType, visitBody)
            if (returnType != "void" && body != null && !guaranteesReturn(body)) {
                diagnostics += Diagnostic(
                    diagnosticRange,
                    "Function `${functionName ?: "anonymous"}` must return a value on every path",
                    DiagnosticSeverity.Error,
                    "mcfpp"
                )
            }
        }

        private fun withFunctionReturnType(typeName: String, block: () -> Unit) {
            functionReturnTypes.addLast(typeName)
            try {
                block()
            } finally {
                functionReturnTypes.removeLast()
            }
        }

        private fun guaranteesReturn(block: mcfppParser.CurlBlockContext): Boolean {
            return block.statement().any(::guaranteesReturn)
        }

        private fun guaranteesReturn(block: mcfppParser.BlockContext): Boolean {
            return block.curlBlock()?.let(::guaranteesReturn)
                ?: block.statement()?.let(::guaranteesReturn)
                ?: false
        }

        private fun guaranteesReturn(statement: mcfppParser.StatementContext): Boolean {
            if (statement.returnStatement() != null) {
                return true
            }
            statement.doWhileStatement()?.let { loop ->
                if (guaranteesReturn(loop.block())) {
                    return true
                }
            }
            val conditional = statement.ifStatement() ?: return false
            val elseBlock = conditional.elseStatement()?.block() ?: return false
            return guaranteesReturn(conditional.block()) &&
                conditional.elseIfStatement().all { guaranteesReturn(it.block()) } &&
                guaranteesReturn(elseBlock)
        }

        private fun validateFunctionCall(ctx: mcfppParser.FunctionCallContext, target: MCFPPSymbol) {
            val readOnlyArguments = ctx.arguments()?.readOnlyArgs()?.expressionList()?.expression().orEmpty()
            val typeSubstitutions = typeParameterSubstitutions(target, readOnlyArguments.map { it.text })
            diagnostics += MCFPPMacroCallChecker.check(ctx, target, document, resolveLocalSymbol, resolveGlobalSymbol,
                ::isAssignable, ::contextRange, typeSubstitutions)
            val normal = ctx.arguments()?.normalArgs()
            val expressions = ctx.callArgumentNodes()
            val names = normal.argumentNodeNames()
            val contextNames = target.contextParameters.mapNotNull { it.name }.toSet()
            val ordinary = expressions.indices.filter { names.getOrNull(it) !in contextNames }
            if (target.contextParameters.isNotEmpty()) {
                diagnostics += validateContextArguments(document, tokenPosition(ctx.start), contextRange(ctx), target,
                    names, expressions, providedContexts.toList(), { inferExpressionType(it) }, ::contextRange)
            }
            if (target.compoundNbtOperands) {
                val operandTypes = listOf(contextRange(ctx) to target.receiverType) + ordinary.map {
                    contextRange(expressions[it]) to inferExpressionType(expressions[it] as? mcfppParser.ExpressionContext)
                }
                for ((at, type) in operandTypes) if (type != null && isDefinitelyNonCompound(type)) {
                    diagnostics += Diagnostic(at, "${target.name} requires compound NBT values, found `$type`",
                        DiagnosticSeverity.Error, "mcfpp")
                }
            }
            validateArgumentGroup(
                callRange = contextRange(ctx),
                functionName = target.name,
                groupLabel = "Read-only argument",
                parameters = target.parameters.filter { it.isReadOnly }.map {
                    if (normalizeDeclaredType(it.typeName) == "Type") it.copy(hasDefault = true) else it
                },
                arguments = readOnlyArguments,
                typeSubstitutions = emptyMap()
            )
            validateArgumentGroup(
                callRange = contextRange(ctx),
                functionName = target.name,
                groupLabel = "Argument",
                parameters = target.parameters.filterNot { it.isReadOnly },
                arguments = ordinary.map { expressions[it] },
                typeSubstitutions = typeSubstitutions,
                names = ordinary.map { names.getOrNull(it) }
            )
        }

        private fun isDefinitelyNonCompound(type: String): Boolean {
            val actual = expandTypeAlias(type)
            if (StructuralTypes.fields(actual) != null) return false
            val alternatives = MCFPPLiteralTypes.union(actual)
            if (alternatives.isNotEmpty()) return alternatives.all(::isDefinitelyNonCompound)
            return normalizeDeclaredType(MCFPPLiteralTypes.widen(actual)) in nonCompoundNbtTypes
        }

        private fun validateArgumentGroup(
            callRange: Range,
            functionName: String,
            groupLabel: String,
            parameters: List<MCFPPFunctionParameter>,
            arguments: List<ParserRuleContext>,
            typeSubstitutions: Map<String, String>,
            names: List<String?> = emptyList()
        ) {
            val requiredCount = parameters.count { !it.hasDefault }
            val suppliedCount = arguments.size
            if (suppliedCount !in requiredCount..parameters.size) {
                val expectedCount = if (requiredCount == parameters.size) {
                    parameters.size.toString()
                } else {
                    "$requiredCount..${parameters.size}"
                }
                diagnostics += Diagnostic(
                    callRange,
                    "$groupLabel count mismatch for `$functionName`: expected $expectedCount, found $suppliedCount",
                    DiagnosticSeverity.Error,
                    "mcfpp"
                )
            }
            arguments.forEachIndexed { index, expression ->
                val name = names.getOrNull(index)
                val parameter = if (name == null) parameters.getOrNull(index) else parameters.firstOrNull { it.name == name }
                if (parameter == null) {
                    if (name != null) diagnostics += Diagnostic(contextRange(expression), "Unknown argument `$name` for `$functionName`", DiagnosticSeverity.Error, "mcfpp")
                    return@forEachIndexed
                }
                val expectedType = substituteTypeParameters(parameter.typeName, typeSubstitutions)
                if (directInlineLambda(expression) != null && MCFPPValueMembers.callbackSignature(expectedType) != null) return@forEachIndexed
                val actualType = inferExpressionType(expression as? mcfppParser.ExpressionContext, expectedType)
                if (!isAssignable(expectedType, actualType)) {
                    diagnostics += Diagnostic(
                        contextRange(expression),
                        "$groupLabel type mismatch for `$functionName` at #${index + 1}: expected `$expectedType`, found `${MCFPPLiteralTypes.diagnosticType(expectedType, actualType)}`",
                        DiagnosticSeverity.Error,
                        "mcfpp"
                    )
                }
            }
        }
    }

    private fun inferExpressionType(ctx: mcfppParser.ExpressionContext?, expectedType: String? = null): String? {
        if (ctx == null) {
            return null
        }
        val text = ctx.text
        val emptyBraces = text.startsWith('{') && text.filterNot(Char::isWhitespace) == "{}"
        if (emptyBraces && expectedType != null && functionResult(expandTypeAlias(expectedType)) != null)
            return "()->void"
        contextualLiteralType(ctx.start.startIndex, ctx.stop.stopIndex + 1)?.let { return it }
        if (emptyBraces) return "nbt"
        contextualDecimalType(text, expectedType)?.let { return it }
        if (expectedType != null && text.startsWith('[')) MCFPPVectors.literal(expectedType,
            unwrapExpression<mcfppParser.NbtListContext>(ctx), visibleGlobals) { inferExpressionType(it) }?.let { return it }
        if (expectedType != null && ctx.lambdaCallExpression() == null) top.mcfpp.syntax.ExpressionShape.resultCall(ctx)?.let { call ->
            val selector = call.parent?.parent as? mcfppParser.SelectorContext
            val chain = selector?.parent as? mcfppParser.VarWithSelectorContext
            val owner = chain?.let { inferVarWithSelectorType(it, selector) }
            val member = owner?.let { resolveMemberSymbol(it, IdentifierSyntax.canonicalName(call.namespaceID().text), tokenPosition(call.start)) }
            datResult(owner, call, expectedType) { member?.typeName }?.let { return it }
            if (selector != null && owner != null && call.namespaceID().text == "filter")
                narrowing.filterResult(owner, call.callArgumentNodes(), expectedType, tokenPosition(call.start))?.let { return it }
            inferFunctionCallType(call, expectedType, member)?.let { return it }
        }
        ctx.lambdaCallExpression()?.let { chain ->
            var owner = inferJvmAccessType(chain.jvmAccessExpression()) ?: inferFunctionCallType(chain.functionCall())
            val trailing = chain.inlineLambda()
            val lastBeforeLambda = chain.selector().lastOrNull { it.stop.tokenIndex < trailing.start.tokenIndex }
            for (selector in chain.selector()) {
                owner = inferSelector(owner, selector, selector.inlineLambda() ?: trailing.takeIf { selector === lastBeforeLambda },
                    expectedType.takeIf { selector === chain.selector().lastOrNull() })
            }
            return owner
        }
        return inferCommonBinaryOperatorType(ctx.commonBinaryOperatorExpression())
    }

    private fun inferCommonBinaryOperatorType(ctx: mcfppParser.CommonBinaryOperatorExpressionContext?): String? {
        if (ctx == null) {
            return null
        }
        if (ctx.op.isNotEmpty()) {
            return "any"
        }
        return inferConditionalOrType(ctx.conditionalOrExpression(0))
    }

    private fun inferConditionalOrType(ctx: mcfppParser.ConditionalOrExpressionContext?): String? {
        if (ctx == null) {
            return null
        }
        if (ctx.op.isNotEmpty()) {
            return "bool"
        }
        return inferConditionalAndType(ctx.conditionalAndExpression(0))
    }

    private fun inferConditionalAndType(ctx: mcfppParser.ConditionalAndExpressionContext?): String? {
        if (ctx == null) {
            return null
        }
        if (ctx.op.isNotEmpty()) {
            return "bool"
        }
        return inferEqualityType(ctx.equalityExpression(0))
    }

    private fun inferEqualityType(ctx: mcfppParser.EqualityExpressionContext?): String? {
        if (ctx == null) {
            return null
        }
        if (ctx.op.isNotEmpty()) {
            return "bool"
        }
        return inferRelationalType(ctx.relationalExpression(0))
    }

    private fun inferRelationalType(ctx: mcfppParser.RelationalExpressionContext?): String? {
        if (ctx == null) {
            return null
        }
        if (ctx.op.isNotEmpty()) {
            return "bool"
        }
        val elvis = ctx.elvisExpression(0) ?: return null
        val left = inferAdditiveType(elvis.additiveExpression())
        val fallback = elvis.elvisOperand().firstOrNull()?.additiveExpression()?.let(::inferAdditiveType)
        return if (elvis.ELVIS().isNotEmpty()) left?.removeSuffix("?") ?: fallback else left
    }

    private fun inferAdditiveType(ctx: mcfppParser.AdditiveExpressionContext?): String? {
        if (ctx == null) {
            return null
        }
        if (ctx.op.isEmpty()) return inferMultiplicativeType(ctx.multiplicativeExpression().firstOrNull())
        val operands = ctx.multiplicativeExpression().mapNotNull(::inferMultiplicativeType)
        if (operands.isEmpty()) {
            return null
        }
        MCFPPLiteralTypes.foldedInt(operands, ctx.op.map { it.text })?.let { return it }
        val bases = operands.map(::normalizeBaseType)
        if (bases.any(top.mcfpp.language.VectorTypes::isSpelling)) return MCFPPVectors.arithmetic(bases, ctx.op)
        if (ctx.op.any { it.text == "+" } && bases.any { it == "string" || it == "text" }) return if (bases.all { it == "string" }) "string" else "text"
        return scoreArithmeticType(bases) ?: widestNumericType(bases) ?: bases.first()
    }

    private fun inferMultiplicativeType(ctx: mcfppParser.MultiplicativeExpressionContext?): String? {
        if (ctx == null) {
            return null
        }
        if (ctx.op.isEmpty()) return inferCastType(ctx.castExpression().firstOrNull())
        val operands = ctx.castExpression().mapNotNull(::inferCastType)
        MCFPPLiteralTypes.foldedInt(operands, ctx.op.map { it.text })?.let { return it }
        val bases = operands.map(::normalizeBaseType)
        if (bases.any(top.mcfpp.language.VectorTypes::isSpelling)) return MCFPPVectors.arithmetic(bases, ctx.op)
        return scoreArithmeticType(bases) ?: widestNumericType(bases) ?: bases.firstOrNull()
    }

    private fun inferCastType(ctx: mcfppParser.CastExpressionContext?): String? {
        if (ctx == null) {
            return null
        }
        return ctx.type()?.text?.trim() ?: inferUnaryType(ctx.unaryExpression())
    }

    private fun inferUnaryType(ctx: mcfppParser.UnaryExpressionContext?): String? {
        if (ctx == null) {
            return null
        }
        if (ctx.EXCL() != null) {
            return "bool"
        }
        if (ctx.SUB() != null) {
            return MCFPPLiteralTypes.valueScalar(ctx.text)?.canonical ?: inferUnaryType(ctx.unaryExpression())?.let(MCFPPLiteralTypes::widen)
        }
        return inferVarWithSelectorType(ctx.rightVarExpression()?.varWithSelector())
    }

    private fun inferVarWithSelectorType(ctx: mcfppParser.VarWithSelectorContext?, stopBefore: mcfppParser.SelectorContext? = null): String? {
        ctx ?: return null
        var currentType = inferJvmAccessType(ctx.jvmAccessExpression())
        // Bare type names are Type values; selecting a static or enum member uses
        // the declaration's own member scope.
        if (currentType == "Type" && ctx.selector().isNotEmpty()) {
            val name = ctx.jvmAccessExpression()?.propertyOperator()?.primary()?.`var`()?.varWithSuffix()?.Identifier()?.text?.let(IdentifierSyntax::canonicalName)
            if (name != null) {
                val symbol = resolveLocalSymbol(name, tokenPosition(ctx.start)) ?: resolveGlobalSymbol(name, tokenPosition(ctx.start))
                currentType = symbol?.typeName ?: currentType
            }
        }
        for (selector in ctx.selector()) {
            if (selector === stopBefore) break
            if (selector.EXCL().isNotEmpty()) {
                currentType = currentType?.removeSuffix("?")
                continue
            }
            val optional = selector.SAFE_DOT() != null
            currentType = inferSelector(currentType?.removeSuffix("?"), selector, selector.inlineLambda())
            if (optional && currentType != null) currentType = currentType.removeSuffix("?") + "?"
        }
        return currentType
    }

    private fun inferSelector(owner: String?, selector: mcfppParser.SelectorContext, callback: mcfppParser.InlineLambdaContext?, expected: String? = null): String? {
        if (owner == null) return null
        val call = selector.`var`()?.functionCall()
        val name = selector.memberKeyword()?.text ?: call?.namespaceID()?.text?.let(IdentifierSyntax::canonicalName) ?: selector.`var`()?.varWithSuffix()?.Identifier()?.text?.let(IdentifierSyntax::canonicalName)
        val arguments = call?.arguments() ?: selector.arguments()
        if (name == "filter") narrowing.filterResult(owner, arguments?.normalArgs().argumentNodes() + listOfNotNull(callback),
            expected, tokenPosition(selector.start))?.let { return it }
        call?.let(::functionCallOccurrence)?.let(resolveCallSymbol)?.takeIf { it.isMacro }?.typeName?.let { return it }
        if (call != null) datResult(owner, call) { resolveMemberSymbol(owner, "dat", tokenPosition(call.start))?.typeName }?.let { return it }
        if (arguments != null || callback != null) MCFPPBuiltinCallInference.result(owner, name,
            arguments?.normalArgs().argumentNodes() + listOfNotNull(callback), { inferExpressionType(it) }, ::callbackType,
            arguments?.readOnlyArgs()?.expressionList()?.expression().orEmpty().map { it.text })?.let { return it }
        selector.memberKeyword()?.let { return resolveMemberSymbol(owner, it.text, tokenPosition(it.start))?.typeName }
        return inferMemberVarType(owner, selector.`var`())
    }
    private fun displayAssignmentType(target: mcfppParser.VarWithSelectorContext): String? {
        var owner = inferJvmAccessType(target.jvmAccessExpression())
        val selectors = target.selector()
        for ((index, selector) in selectors.withIndex()) {
            val name = selector.memberKeyword()?.text ?: selector.`var`()?.varWithSuffix()?.Identifier()?.text?.let(IdentifierSyntax::canonicalName) ?: return null
            if (index == selectors.lastIndex) return top.mcfpp.language.EntityBuiltins.member(owner, name)?.writeType()
            owner = resolveMemberSymbol(owner ?: return null, name, tokenPosition(selector.start))?.typeName
        }
        return null
    }
    private fun inferJvmAccessType(ctx: mcfppParser.JvmAccessExpressionContext?): String? {
        if (ctx == null) {
            return null
        }
        return inferPropertyOperatorType(ctx.propertyOperator())
    }
    private fun inferPropertyOperatorType(ctx: mcfppParser.PropertyOperatorContext?): String? {
        if (ctx == null) {
            return null
        }
        return inferPrimaryType(ctx.primary())
    }

    private fun inferPrimaryType(ctx: mcfppParser.PrimaryContext?): String? {
        if (ctx == null) {
            return null
        }
        ctx.range()?.let { return "range" }
        ctx.value()?.let { return inferValueType(it) }
        ctx.`var`()?.let { return inferVarType(it) }
        if (ctx.THIS() != null) {
            val currentType = document.innermostTypeScope(tokenPosition(ctx.start))?.name ?: return null
            return if (entityMemberFunctionAt(tokenPosition(ctx.start), currentType)) {
                MCFPPEntityTemplates.referenceType(currentType)
            } else {
                currentType
            }
        }
        if (ctx.SUPER() != null) {
            val currentType = document.innermostTypeScope(tokenPosition(ctx.start))?.name ?: return null
            val parent = visibleGlobals.firstOrNull { it.name == currentType && it.topLevel }?.superTypes?.firstOrNull()
            return if (parent != null && entityMemberFunctionAt(tokenPosition(ctx.start), currentType)) {
                MCFPPEntityTemplates.referenceType(parent)
            } else {
                parent
            }
        }
        if (ctx.type() != null) {
            return "Type"
        }
        return null
    }

    private fun entityMemberFunctionAt(position: Position, type: String): Boolean =
        document.symbols.any { symbol ->
            symbol.isEntityMember && symbol.kind == SymbolKind.Method &&
                symbol.containerName?.substringBefore('<')?.substringAfterLast(':')?.trim() ==
                type.substringBefore('<').substringAfterLast(':').trim() &&
                containsPosition(symbol.fullRange, position)
        }

    private fun containsPosition(range: Range, position: Position): Boolean =
        !(position.line < range.start.line || position.line == range.start.line &&
            position.character < range.start.character) &&
            !(position.line > range.end.line || position.line == range.end.line &&
                position.character > range.end.character)

    private fun inferVarType(ctx: mcfppParser.VarContext?): String? {
        if (ctx == null) {
            return null
        }
        ctx.bucketExpression()?.expression()?.let { return inferExpressionType(it) }
        ctx.varWithSuffix()?.let { return inferVarWithSuffixType(it) }
        ctx.functionCall()?.let { return inferFunctionCallType(it) }
        return null
    }

    private fun inferVarWithSuffixType(ctx: mcfppParser.VarWithSuffixContext?): String? {
        if (ctx == null) {
            return null
        }
        val identifier = ctx.Identifier()?.text?.let(IdentifierSyntax::canonicalName) ?: return null
        lambdaBindings.lastOrNull { identifier in it }?.get(identifier)?.let { return it }
        val position = tokenPosition(ctx.start)
        val symbol = resolveLocalSymbol(identifier, position)
            ?: resolveGlobalSymbol(identifier, position)
        var typeName = if (symbol?.kind in setOf(SymbolKind.Class, SymbolKind.Enum, SymbolKind.TypeParameter)) {
            "Type"
        } else if (symbol?.kind in setOf(SymbolKind.Function, SymbolKind.Method)) {
            MCFPPFunctionValue(symbol!!.parameters, symbol.typeName ?: "void", symbol.contextParameters.map { it.typeName }).typeName()
        } else symbol?.let { narrowedType(it, position) ?: inferredSymbolTypes[symbolIdentityKey(it)] ?: declarationType(it) }
        repeat(ctx.identifierSuffix().size) {
            typeName = applyIndexType(typeName)
        }
        return typeName
    }

    private fun inferFunctionCallType(ctx: mcfppParser.FunctionCallContext?, expectedType: String? = null,
                                      member: MCFPPSymbol? = null): String? {
        if (ctx == null) return null
        ctx.namespaceID()?.VecType()?.text?.let { return MCFPPVectors.constructor(it, document.targetVersion)?.typeName }
        MCFPPDocumentIndex.referenceFactoryType(ctx.text)?.let { return it }
        val occurrence = functionCallOccurrence(ctx) ?: return null
        val symbol = member?.asCallableMember(resolveEnumDeclaration) ?: member ?: resolveCallSymbol(occurrence) ?: return null
        val parameters = symbol.parameters.filter { it.isReadOnly && normalizeDeclaredType(it.typeName) == "Type" }
            .mapNotNull { it.name } + symbol.typeParameters
        val explicit = typeParameterSubstitutions(symbol, occurrence.readOnlyArguments)
        val partiallyBound = MCFPPValueMembers.substitute(symbol.copy(typeParameters = parameters.distinct()), explicit)
        val arguments = ctx.callArgumentNodes()
        val bound = MCFPPValueMembers.instantiate(partiallyBound, arguments.size, ::genericFieldType) { index, _ ->
            inferExpressionType(arguments.getOrNull(index) as? mcfppParser.ExpressionContext)
        }
        val returnType = bound.typeName ?: bound.detail ?: return null
        val inferred = top.mcfpp.language.GenericTypeArguments.fromResult(returnType,
            expectedType?.let(::expandTypeAlias), bound.typeParameters.toSet(), emptyMap(), ::genericFieldType)
        return substituteTypeParameters(returnType, inferred)
    }

    private fun functionCallOccurrence(ctx: mcfppParser.FunctionCallContext): MCFPPReferenceOccurrence? {
        val identifiers = ctx.namespaceID()?.getTokens(mcfppParser.Identifier).orEmpty()
        val nameToken = identifiers.lastOrNull()?.symbol ?: return null
        val position = tokenPosition(nameToken)
        val readOnlyArguments = ctx.arguments()?.readOnlyArgs()?.expressionList()?.expression().orEmpty()
        val normalArguments = ctx.callArgumentNodes()
        return MCFPPReferenceOccurrence(
            name = IdentifierSyntax.canonicalName(nameToken.text),
            range = tokenRange(nameToken),
            enclosingTypeScopeId = document.innermostTypeScope(position)?.id,
            enclosingFunctionScopeId = document.innermostFunctionScope(position)?.id,
            isCall = true,
            namespaceQualifier = identifiers.dropLast(1).joinToString(".") { it.text }.takeIf { it.isNotEmpty() },
            readOnlyArguments = readOnlyArguments.map { it.text },
            normalArguments = normalArguments.map { it.sourceText() },
            readOnlyArgumentRanges = readOnlyArguments.map(::contextRange),
            normalArgumentRanges = normalArguments.map(::contextRange)
        )
    }

    internal fun callbackType(expression: ParserRuleContext?, source: String, inputs: List<String>): String? =
        (directInlineLambda(expression) ?: MCFPPBuiltinCallInference.parseCallback(source))?.let { callbackType(it, inputs) }

    private fun callbackType(callback: mcfppParser.InlineLambdaContext, inputs: List<String>): String? {
        lambdaBindings.addLast(MCFPPBuiltinCallInference.bindings(callback, inputs) ?: return null)
        return try { MCFPPBuiltinCallInference.callbackType(callback, inputs) { inferExpressionType(it) } }
        finally { lambdaBindings.removeLast() }
    }

    private fun inferMemberVarType(ownerType: String?, ctx: mcfppParser.VarContext?): String? {
        if (ownerType == null || ctx == null) return null
        ctx.functionCall()?.let { call ->
            functionCallOccurrence(call)?.let(resolveCallSymbol)?.takeIf { it.isMacro }?.typeName?.let { return it }
            val member = resolveMemberSymbol(ownerType, IdentifierSyntax.canonicalName(call.namespaceID().text), tokenPosition(call.start))
            if (member?.isSynthetic == true && member.asCallableMember(resolveEnumDeclaration) == null) return member.typeName
            return inferFunctionCallType(call, member = member)
        }
        ctx.varWithSuffix()?.let {
            val name = it.Identifier()?.text?.let(IdentifierSyntax::canonicalName) ?: return null
            var typeName = resolveMemberSymbol(ownerType, name, tokenPosition(it.start))?.typeName
            repeat(it.identifierSuffix().size) {
                typeName = applyIndexType(typeName)
            }
            return typeName
        }
        ctx.bucketExpression()?.expression()?.let { return inferExpressionType(it) }
        return null
    }

    private fun inferValueType(ctx: mcfppParser.ValueContext): String? {
        if (ctx.multiLineStringLiteral()?.multiLineStringContent()?.any { it.multiLineStringExpression() != null } == true) {
            return "text"
        }
        ctx.LineString()?.let { return MCFPPLiteralTypes.valueScalar(it.text)?.canonical ?: "string" }
        if (ctx.multiLineStringLiteral() != null) {
            return "string"
        }
        if (ctx.TargetSelector() != null) {
            return "selector"
        }
        if (ctx.NULL() != null) {
            return "null"
        }
        ctx.coordinate()?.let {
            return if (it.coordinateDimension().size >= 3) "pos3" else "pos2"
        }
        ctx.nbtValue()?.let { return inferNbtType(it) }
        return null
    }

    private fun inferNbtType(ctx: mcfppParser.NbtValueContext): String? {
        return when {
            ctx.nbtBool() != null || ctx.nbtByte() != null || ctx.nbtShort() != null || ctx.nbtInt() != null ||
                ctx.nbtLong() != null || ctx.nbtFloat() != null || ctx.nbtDouble() != null ->
                MCFPPLiteralTypes.valueScalar(ctx.text)?.canonical
            ctx.nbtList() != null -> {
                val elements = ctx.nbtList().expression().map { inferExpressionType(it)?.let(MCFPPLiteralTypes::widen) }.distinct()
                "list<${elements.singleOrNull() ?: "any"}>"
            }
            ctx.nbtByteArray() != null -> "ByteArray"
            ctx.nbtIntArray() != null -> "IntArray"
            ctx.nbtLongArray() != null -> "LongArray"
            ctx.LineString() != null -> MCFPPLiteralTypes.valueScalar(ctx.text)?.canonical ?: "string"
            ctx.nbtCompound() != null -> ctx.nbtCompound().nbtKeyValuePair().joinToString(", ", "{ ", " }") { field ->
                val name = field.key.text.trim('"', '\'')
                val type = field.expression()?.let(::inferExpressionType)
                    ?: resolveLocalSymbol(name, tokenPosition(field.start))?.typeName
                    ?: "any"
                "$name: $type"
            }
            else -> "nbt"
        }
    }

    internal fun expressionType(expression: mcfppParser.ExpressionContext): String? = inferExpressionType(expression)

    private fun contextualDecimalType(source: String, expectedType: String?): String? =
        expectedType?.let { MCFPPLiteralTypes.contextualDecimal(source, it, ::expandTypeAlias, ::isAssignable) }

    internal fun expressionType(expression: String, offset: Int, expectedType: String? = null): String? {
        val cacheKey = offset to expression
        if (expectedType == null && cacheKey in expressionTypeCache) return expressionTypeCache[cacheKey]
        val parsed = document.expressionAt(offset, expression)
        contextualDecimalType(parsed?.text ?: expression, expectedType)?.let { return it }
        parsed?.let { return inferExpressionType(it, expectedType) }
        val lexer = mcfppLexer(CharStreams.fromString(expression))
        lexer.removeErrorListeners()
        val tokens = CommonTokenStream(lexer)
        tokens.fill()
        val prefix = document.analysisText.take(offset)
        val lineOffset = prefix.count { it == '\n' }
        val columnOffset = prefix.substringAfterLast('\n').length
        for (token in tokens.tokens.filterIsInstance<org.antlr.v4.runtime.CommonToken>()) {
            token.text = token.text
            if (token.line == 1) token.charPositionInLine += columnOffset
            token.line += lineOffset
            token.startIndex += offset
            token.stopIndex += offset
        }
        val parser = mcfppParser(tokens)
        parser.removeErrorListeners()
        return inferExpressionType(parser.expression(), expectedType).also {
            if (expectedType == null) expressionTypeCache[cacheKey] = it
        }
    }

    internal fun isAssignable(expectedType: String?, actualType: String?): Boolean {
        val key = expectedType to actualType
        if (!assignmentChecks.add(key)) return true
        return try { isAssignableTypes(expectedType, actualType) } finally { assignmentChecks.remove(key) }
    }

    private fun isAssignableTypes(expectedType: String?, actualType: String?): Boolean {
        if (expectedType.isNullOrBlank() || actualType.isNullOrBlank()) {
            return true
        }
        if ("->" in expectedType && "->" in actualType && StructuralTypes.compact(expectedType) == StructuralTypes.compact(actualType)) return true
        val expectedTemplate = MCFPPEntityTemplates.templateOf(expectedType)
        val actualTemplate = MCFPPEntityTemplates.templateOf(actualType)
        if (expectedTemplate != null) {
            if (actualTemplate != null) {
                return expectedTemplate == actualTemplate || isSubtype(actualTemplate, expectedTemplate)
            }
            if (normalizeDeclaredType(actualType) == "entity") return true
        }
        if (actualTemplate != null && normalizeDeclaredType(expectedType) == "entity") return true
        val resolvedExpectedType = expandTypeAlias(expectedType)
        val resolvedActualType = expandTypeAlias(actualType)
        MCFPPLiteralTypes.assignable(resolvedExpectedType, resolvedActualType, resolveEnumDeclaration, resolveEnumMember, ::isAssignable)
            ?.let { return it }
        val expectedIntersection = StructuralTypes.components(resolvedExpectedType, '&')
        if (expectedIntersection.isNotEmpty()) return expectedIntersection.all { isAssignable(it, resolvedActualType) }
        val schema = MCFPPTemplateLiterals(visibleGlobals, resolveImportedType) { _, _ -> true }
        val expectedFields = schema.fields(resolvedExpectedType)
        val actualFields = schema.fields(resolvedActualType)
        if (expectedFields != null && actualFields != null && resolvedExpectedType != resolvedActualType) {
            return expectedFields.all { field ->
                val other = actualFields.firstOrNull { it.name == field.name }
                if (other == null) field.typeName?.endsWith('?') == true
                else if (other.typeName?.endsWith('?') == true && field.typeName?.endsWith('?') != true) false
                else isAssignable(field.typeName?.removeSuffix("?"), other.typeName?.removeSuffix("?"))
            }
        }
        val expected = normalizeDeclaredType(resolvedExpectedType)
        val actual = normalizeDeclaredType(resolvedActualType)
        val actualVector = top.mcfpp.language.VectorTypes.parse(actual)
        top.mcfpp.language.VectorTypes.parse(expected)?.let { vector -> if (actualVector != null) return vector == actualVector }
        if (expected == "nbt" && (MCFPPVectors.representation(resolvedActualType, visibleGlobals) != null || actualFields != null || actual in numericRanks ||
                actual in setOf("bool", "string", "nbt", "list", "dict", "ByteArray", "IntArray", "LongArray") ||
                resolveEnumDeclaration(resolvedActualType) != null)) return true
        if (actual == "null") return expectedType.endsWith('?')
        if (StructuralTypes.compact(resolvedExpectedType) == StructuralTypes.compact(resolvedActualType) || expected == "any") {
            return true
        }
        if (expected == "text" && actual == "string") {
            return true
        }
        if (expected in numericRanks && actual in numericRanks) {
            return numericRanks.getValue(actual) <= numericRanks.getValue(expected)
        }
        val expectedGeneric = parseGenericType(resolvedExpectedType)
        val actualGeneric = parseGenericType(resolvedActualType)
        if (expectedGeneric != null && actualGeneric != null && expectedGeneric.first == actualGeneric.first && expectedGeneric.second.size == actualGeneric.second.size) {
            return expectedGeneric.second.zip(actualGeneric.second).all { (left, right) -> isAssignable(left, right) && isAssignable(right, left) }
        }
        if (expected == actual.substringAfterLast(':') && expectedGeneric?.second.orEmpty().isEmpty() &&
            actualGeneric?.second.orEmpty().isEmpty()) {
            return true
        }
        return isSubtype(actual, expected)
    }

    internal fun genericFieldType(owner: String, field: String): String? = narrowing.fieldType(expandTypeAlias(owner), field)

    private fun expandTypeAlias(typeName: String, visited: Set<String> = emptySet()): String {
        val normalized = normalizeDeclaredType(typeName)
        if (normalized in visited) {
            return typeName
        }
        val aliasTarget = visibleGlobals
            .asSequence()
            .filter { it.topLevel && it.kind == SymbolKind.TypeParameter }
            .firstOrNull { normalizeDeclaredType(it.name) == normalized }
            ?.typeName
            ?.takeIf { normalizeDeclaredType(it) != normalized }
            ?: return typeName
        return expandTypeAlias(aliasTarget, visited + normalized)
    }

    private fun isSubtype(actualType: String, expectedType: String): Boolean {
        if (ContextBuiltins.isType(actualType) && ContextBuiltins.isType(expectedType)) return ContextBuiltins.isSubtype(actualType, expectedType)
        if (expectedType == "entity" && actualType == "selector") return true
        val entityKind = MCFPPEntityTemplates.kindOf(visibleGlobals, actualType)
        if (entityKind != null && expectedType in top.mcfpp.language.EntityBuiltins.owners(entityKind)) return true
        val typesByName = visibleGlobals
            .asSequence()
            .filter { it.topLevel && it.superTypes.isNotEmpty() }
            .groupBy { normalizeDeclaredType(it.name) }
        val pending = ArrayDeque<String>()
        val visited = mutableSetOf<String>()
        pending.addLast(actualType)
        while (pending.isNotEmpty()) {
            val current = pending.removeFirst()
            if (!visited.add(current)) {
                continue
            }
            typesByName[current].orEmpty().forEach { symbol ->
                symbol.superTypes.forEach { superType ->
                    val normalizedSuperType = normalizeDeclaredType(superType)
                    if (normalizedSuperType == expectedType) {
                        return true
                    }
                    if (normalizedSuperType !in visited) {
                        pending.addLast(normalizedSuperType)
                    }
                }
            }
        }
        return false
    }

    private fun widestNumericType(types: List<String>): String? {
        val ranked = types.mapNotNull { type -> numericRanks[normalizeBaseType(type)]?.let { rank -> rank to normalizeBaseType(type) } }
        return ranked.maxByOrNull { it.first }?.second
    }

    private fun applyIndexType(typeName: String?): String? {
        typeName?.nbtReferenceValue()?.let { value -> return applyIndexType(value)?.let { "NBTRef<$it>" } }
        top.mcfpp.language.VectorTypes.parse(typeName?.let(::expandTypeAlias))?.let { return it.component() }
        val parsed = parseGenericType(typeName) ?: return null
        return when (parsed.first) {
            "list" -> parsed.second.firstOrNull() ?: "any"
            "ByteArray" -> "byte"
            "IntArray" -> "int"
            "LongArray" -> "long"
            "map", "dict" -> parsed.second.getOrNull(1) ?: "any"
            else -> null
        }
    }

    private fun parseGenericType(typeName: String?): Pair<String, List<String>>? =
        MCFPPLiteralTypes.generic(typeName)?.let { (base, arguments) -> normalizeDeclaredType(base) to arguments }

    private fun normalizeDeclaredType(typeName: String?): String {
        val base = typeName.orEmpty().substringBefore('?').substringBefore('<').trim()
        val resolved = resolveImportedType(base).substringAfterLast(':').trim()
        return if (resolved == "type") "Type" else resolved
    }

    private fun normalizeBaseType(typeName: String): String =
        normalizeDeclaredType(MCFPPLiteralTypes.memberOwner(typeName) ?: typeName)

    private fun typeMismatchDiagnostic(range: Range, expectedType: String?, actualType: String?, subject: String): Diagnostic {
        return Diagnostic(
            range,
            "Type mismatch for `$subject`: expected `${expectedType ?: "unknown"}`, found `${MCFPPLiteralTypes.diagnosticType(expectedType ?: "unknown", actualType)}`",
            DiagnosticSeverity.Error,
            "mcfpp"
        )
    }

    private fun tokenPosition(token: org.antlr.v4.runtime.Token): Position = Position(token.line - 1, token.charPositionInLine)

    private fun tokenRange(token: org.antlr.v4.runtime.Token): Range {
        val start = tokenPosition(token)
        return Range(start, Position(start.line, start.character + token.text.length))
    }

    private fun contextRange(ctx: ParserRuleContext): Range {
        val start = tokenPosition(ctx.start)
        val stop = ctx.stop ?: ctx.start
        return Range(start, Position(stop.line - 1, stop.charPositionInLine + stop.text.length))
    }

    companion object {
        private val nonCompoundNbtTypes = setOf("bool", "byte", "short", "int", "long", "float", "double",
            "string", "list", "ImmutableList", "ByteArray", "IntArray", "LongArray", "null")
        private val numericRanks = mapOf(
            "byte" to 1,
            "short" to 2,
            "int" to 3,
            "long" to 4,
            "float" to 5,
            "double" to 6
        )
    }
}
